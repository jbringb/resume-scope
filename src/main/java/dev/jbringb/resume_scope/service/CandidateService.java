package dev.jbringb.resume_scope.service;

import dev.jbringb.resume_scope.api.dto.CandidateResponse;
import dev.jbringb.resume_scope.db.generated.tables.records.CandidateRecord;
import dev.jbringb.resume_scope.pdf.PdfTextExtractor;
import dev.jbringb.resume_scope.repository.CandidateRepository;
import dev.jbringb.resume_scope.repository.JobRoleRepository;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@Service
@RequiredArgsConstructor
public class CandidateService {

    // Hard cap on a single uploaded file, enforced in code (not just spring.webflux.multipart.*
    // config) so a single huge file can never be buffered whole into JVM heap regardless of how
    // multipart parsing is configured.
    private static final int MAX_UPLOAD_BYTES = 20 * 1024 * 1024;

    private final JobRoleRepository jobRoleRepo;
    private final CandidateRepository candidateRepo;
    private final PdfTextExtractor pdfTextExtractor;
    private final TransactionRunner transactionRunner;

    public Mono<List<CandidateResponse>> list(UUID jobRoleId) {
        return ensureJobRole(jobRoleId)
                .thenMany(candidateRepo.findByJobRoleId(jobRoleId))
                .map(this::toDto)
                .collectList();
    }

    // Reads and text-extracts every file before any DB write, so a bad extension or a corrupt PDF
    // anywhere in the batch fails the whole upload with zero writes. The N inserts then run in one
    // transaction, so a failure among them (e.g. a filename over the DB's length limit) rolls back
    // every insert in this batch too — either all candidates in the request are created, or none
    // are; a retry can never create duplicates for files that "silently" succeeded on a prior
    // partial failure.
    public Mono<List<CandidateResponse>> uploadPdfs(UUID jobRoleId, Flux<FilePart> files) {
        return ensureJobRole(jobRoleId)
                // The multipart parser enforces the same cap while the body is still arriving. Each file is read and
                // extracted before the next one, so a batch never holds more than one PDF in heap.
                .thenMany(files.onErrorMap(DataBufferLimitException.class, e -> tooLarge())
                        .concatMap(part -> readFileBytes(part).flatMap(this::extractText)))
                .collectList()
                .flatMap(filesWithText -> transactionRunner.runInTransaction(ctx -> Flux.fromIterable(filesWithText)
                        .concatMap(f -> candidateRepo.insert(ctx, jobRoleId, f.filename(), f.text()))
                        .map(this::toDto)
                        .collectList()));
    }

    public Mono<Void> delete(UUID jobRoleId, UUID candidateId) {
        return ensureJobRole(jobRoleId)
                .then(candidateRepo.deleteByIdAndJobRoleId(candidateId, jobRoleId))
                .flatMap(deleted -> deleted
                        ? Mono.<Void>empty()
                        : Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "Candidate not found")));
    }

    private Mono<Void> ensureJobRole(UUID jobRoleId) {
        return jobRoleRepo
                .findById(jobRoleId)
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "Job role not found")))
                .then();
    }

    // PDFBox parsing is blocking/CPU-bound — offload it (a legitimate use of boundedElastic).
    private Mono<FileWithText> extractText(FileBytes file) {
        return Mono.fromCallable(() -> new FileWithText(file.filename(), pdfTextExtractor.extract(file.bytes())))
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorMap(
                        IOException.class,
                        e -> new ResponseStatusException(
                                HttpStatus.BAD_REQUEST,
                                "Not a readable PDF (corrupt or password-protected): " + file.filename(),
                                e));
    }

    private static ResponseStatusException tooLarge() {
        return new ResponseStatusException(
                HttpStatus.CONTENT_TOO_LARGE,
                "A file exceeds the %dMB upload limit".formatted(MAX_UPLOAD_BYTES / (1024 * 1024)));
    }

    private Mono<FileBytes> readFilePart(FilePart part) {
        return DataBufferUtils.join(part.content(), MAX_UPLOAD_BYTES)
                .onErrorMap(DataBufferLimitException.class, e -> tooLarge())
                .map(dataBuffer -> {
                    byte[] bytes = new byte[dataBuffer.readableByteCount()];
                    dataBuffer.read(bytes);
                    DataBufferUtils.release(dataBuffer);
                    String name = part.filename() != null ? part.filename() : "cv.pdf";
                    return new FileBytes(bytes, name);
                });
    }

    /** PDF parts only; reject empty or non-pdf names with a 400. */
    private Mono<FileBytes> readFileBytes(FilePart part) {
        String fn = part.filename() != null ? part.filename() : "";
        if (!fn.toLowerCase().endsWith(".pdf")) {
            return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST, "Only PDF files: " + fn));
        }
        return readFilePart(part);
    }

    private CandidateResponse toDto(CandidateRecord r) {
        return new CandidateResponse(r.getId(), r.getJobRoleId(), r.getOriginalFilename(), r.getCreatedAt());
    }

    private record FileBytes(byte[] bytes, String filename) {}

    private record FileWithText(String filename, String text) {}
}
