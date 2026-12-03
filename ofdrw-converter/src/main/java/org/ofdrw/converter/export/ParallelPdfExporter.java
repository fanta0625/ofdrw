package org.ofdrw.converter.export;

import org.apache.pdfbox.multipdf.PDFMergerUtility;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.ofdrw.converter.PdfboxMaker;
import org.ofdrw.reader.OFDReader;
import org.ofdrw.reader.PageInfo;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Converts a single OFD document to PDF with page-range workers.
 *
 * <p>Each worker converts a contiguous page range and saves a temporary PDF.
 * Saving before merging is required because independent PDFBox font subsets
 * must be materialized before PDFMergerUtility copies their resources. The
 * chunk PDFs are merged in page order and the attachments are added once to
 * the final document.</p>
 */
public final class ParallelPdfExporter {
    /** Small documents are faster and use less memory in the serial path. */
    private static final int MIN_PARALLEL_PAGES = 20;
    /** Two workers performed best on the four-core validation machine. */
    private static final int DEFAULT_MAX_WORKERS = 2;

    private final Path sourceOfd;
    private final Path targetPdf;
    private final int requestedWorkers;

    public ParallelPdfExporter(Path sourceOfd, Path targetPdf) {
        this(sourceOfd, targetPdf, 0);
    }

    /**
     * @param workers requested worker count; 0 selects up to two CPUs.
     */
    public ParallelPdfExporter(Path sourceOfd, Path targetPdf, int workers) {
        if (sourceOfd == null || targetPdf == null) {
            throw new IllegalArgumentException("Source OFD and target PDF are required");
        }
        this.sourceOfd = sourceOfd.toAbsolutePath().normalize();
        this.targetPdf = targetPdf.toAbsolutePath().normalize();
        this.requestedWorkers = workers;
    }

    public void export() throws Exception {
        if (!Files.isRegularFile(sourceOfd) || Files.size(sourceOfd) == 0) {
            throw new IllegalArgumentException("Source OFD is missing or empty: " + sourceOfd);
        }
        if (targetPdf.getParent() != null) {
            Files.createDirectories(targetPdf.getParent());
        }
        Files.deleteIfExists(targetPdf);

        int pageCount;
        try (OFDReader reader = new OFDReader(sourceOfd, true)) {
            pageCount = reader.getNumberOfPages();
        }
        if (pageCount <= 0) {
            throw new IllegalArgumentException("Source OFD contains no pages: " + sourceOfd);
        }

        int workers = effectiveWorkers(pageCount);
        if (workers <= 1) {
            exportSerial();
            return;
        }
        exportParallel(pageCount, workers);
    }

    private int effectiveWorkers(int pageCount) {
        if (pageCount < MIN_PARALLEL_PAGES) {
            return 1;
        }
        int selected = requestedWorkers > 0
                ? requestedWorkers
                : Math.min(DEFAULT_MAX_WORKERS, Runtime.getRuntime().availableProcessors());
        return Math.max(1, Math.min(selected, pageCount));
    }

    private void exportSerial() throws Exception {
        try (OFDReader reader = new OFDReader(sourceOfd, true); PDDocument pdf = new PDDocument()) {
            PdfboxMaker maker = new PdfboxMaker(reader, pdf);
            for (PageInfo page : reader.getPageList()) {
                maker.makePage(page);
            }
            maker.addAttachments(reader);
            try (OutputStream output = Files.newOutputStream(targetPdf)) {
                pdf.save(output);
            }
        }
    }

    private void exportParallel(int pageCount, int workers) throws Exception {
        int chunkSize = (pageCount + workers - 1) / workers;
        Path temporaryDirectory = Files.createTempDirectory("ofdrw-parallel-");
        List<Path> chunkFiles = new ArrayList<>();
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        try {
            List<Future<Path>> futures = new ArrayList<>(workers);
            for (int worker = 0; worker < workers; worker++) {
                int start = worker * chunkSize;
                int end = Math.min(pageCount, start + chunkSize);
                if (start >= end) {
                    break;
                }
                Path chunkFile = temporaryDirectory.resolve("chunk-" + worker + ".pdf");
                chunkFiles.add(chunkFile);
                futures.add(executor.submit(() -> convertRange(start, end, chunkFile)));
            }

            for (Future<Path> future : futures) {
                // Wait for all workers before opening the merge destination.
                future.get();
            }

            try (PDDocument merged = new PDDocument()) {
                PDFMergerUtility merger = new PDFMergerUtility();
                for (Path chunkFile : chunkFiles) {
                    try (PDDocument chunk = PDDocument.load(chunkFile.toFile())) {
                        merger.appendDocument(merged, chunk);
                    }
                }
                try (OFDReader reader = new OFDReader(sourceOfd, true)) {
                    new PdfboxMaker(reader, merged).addAttachments(reader);
                }
                try (OutputStream output = Files.newOutputStream(targetPdf)) {
                    merged.save(output);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw e;
        } finally {
            executor.shutdownNow();
            for (Path chunkFile : chunkFiles) {
                Files.deleteIfExists(chunkFile);
            }
            Files.deleteIfExists(temporaryDirectory);
        }
    }

    private Path convertRange(int start, int end, Path chunkFile) throws Exception {
        try (OFDReader reader = new OFDReader(sourceOfd, true); PDDocument pdf = new PDDocument()) {
            PdfboxMaker maker = new PdfboxMaker(reader, pdf);
            List<PageInfo> pages = reader.getPageList();
            for (int index = start; index < end; index++) {
                maker.makePage(pages.get(index));
            }
            try (OutputStream output = Files.newOutputStream(chunkFile)) {
                pdf.save(output);
            }
        }
        return chunkFile;
    }
}
