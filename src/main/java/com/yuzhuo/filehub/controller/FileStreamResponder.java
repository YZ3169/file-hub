package com.yuzhuo.filehub.controller;

import com.yuzhuo.filehub.entity.FileInfo;
import com.yuzhuo.filehub.service.FileStorageService;
import com.yuzhuo.filehub.util.FileMediaTypeResolver;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * 共用的文件流式下载与 Range 响应拼装器，供 FileController、KbController 与 RagInternalController 复用。
 */
@Component
public class FileStreamResponder {

    private static final int MAX_RANGES = 8;
    private static final long MAX_MULTIPART_BYTES = 64L * 1024 * 1024;
    private static final byte[] CRLF = "\r\n".getBytes(StandardCharsets.US_ASCII);

    public ResponseEntity<InputStreamResource> serve(FileStorageService service,
                                                     FileInfo info,
                                                     String rangeHeader,
                                                     boolean inline) {
        long size = info.getFileSize();
        MediaType mediaType = inline
                ? FileMediaTypeResolver.resolveForInline(info.getFileName())
                : MediaType.APPLICATION_OCTET_STREAM;
        boolean useInline = inline && FileMediaTypeResolver.isSafeInline(info.getFileName());
        HttpHeaders headers = downloadHeaders(info, useInline);

        if (rangeHeader == null || rangeHeader.isBlank()) {
            return fullResponse(service, info, headers, mediaType);
        }

        List<HttpRange> ranges;
        try {
            ranges = HttpRange.parseRanges(rangeHeader);
        } catch (IllegalArgumentException e) {
            return rangeNotSatisfiable(size);
        }
        if (ranges.isEmpty()) {
            return fullResponse(service, info, headers, mediaType);
        }
        if (ranges.size() > MAX_RANGES) {
            return rangeNotSatisfiable(size);
        }

        long[][] spans = new long[ranges.size()][];
        long total = 0;
        for (int i = 0; i < ranges.size(); i++) {
            long start;
            long end;
            try {
                start = ranges.get(i).getRangeStart(size);
                end = ranges.get(i).getRangeEnd(size);
            } catch (IllegalArgumentException e) {
                return rangeNotSatisfiable(size);
            }
            if (start < 0 || start >= size || end < start || end >= size) {
                return rangeNotSatisfiable(size);
            }
            total += end - start + 1;
            if (ranges.size() > 1 && total > MAX_MULTIPART_BYTES) {
                return rangeNotSatisfiable(size);
            }
            spans[i] = new long[]{start, end};
        }

        if (spans.length == 1) {
            long start = spans[0][0];
            long end = spans[0][1];
            long length = end - start + 1;
            InputStream in = service.openRangeForRead(info, start, length);
            headers.set(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + size);
            return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                    .headers(headers)
                    .contentType(mediaType)
                    .contentLength(length)
                    .body(new InputStreamResource(new BoundedInputStream(in, length)));
        }
        return multipartResponse(service, info, headers, size, spans);
    }

    private ResponseEntity<InputStreamResource> multipartResponse(FileStorageService service,
                                                                  FileInfo info,
                                                                  HttpHeaders headers,
                                                                  long size,
                                                                  long[][] spans) {
        String boundary = "filehub-" + UUID.randomUUID().toString().replace("-", "");
        long contentLength = 0;
        List<InputStream> parts = new ArrayList<>(spans.length * 3 + 1);
        try {
            for (long[] span : spans) {
                long start = span[0];
                long end = span[1];
                long length = end - start + 1;
                byte[] partHeader = ("--" + boundary + "\r\n"
                        + "Content-Type: application/octet-stream\r\n"
                        + "Content-Range: bytes " + start + "-" + end + "/" + size + "\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII);
                parts.add(new ByteArrayInputStream(partHeader));
                parts.add(new BoundedInputStream(service.openRangeForRead(info, start, length), length));
                parts.add(new ByteArrayInputStream(CRLF));
                contentLength += partHeader.length + length + CRLF.length;
            }
            byte[] closing = ("--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII);
            parts.add(new ByteArrayInputStream(closing));
            contentLength += closing.length;
        } catch (RuntimeException e) {
            parts.forEach(FileStreamResponder::closeQuietly);
            throw e;
        }

        headers.set(HttpHeaders.CONTENT_TYPE, "multipart/byteranges; boundary=" + boundary);
        return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                .headers(headers)
                .contentLength(contentLength)
                .body(new InputStreamResource(new SequenceInputStream(Collections.enumeration(parts))));
    }

    private ResponseEntity<InputStreamResource> fullResponse(FileStorageService service,
                                                             FileInfo info,
                                                             HttpHeaders headers,
                                                             MediaType mediaType) {
        InputStream in = service.openForRead(info);
        return ResponseEntity.ok()
                .headers(headers)
                .contentType(mediaType)
                .contentLength(info.getFileSize())
                .body(new InputStreamResource(in));
    }

    private HttpHeaders downloadHeaders(FileInfo info, boolean inline) {
        String encoded = URLEncoder.encode(info.getFileName(), StandardCharsets.UTF_8).replace("+", "%20");
        HttpHeaders headers = new HttpHeaders();
        String dispositionType = inline ? "inline" : "attachment";
        headers.set(HttpHeaders.CONTENT_DISPOSITION,
                dispositionType + "; filename=\"" + encoded + "\"; filename*=UTF-8''" + encoded);
        if (inline) {
            headers.set("X-Content-Type-Options", "nosniff");
            if (FileMediaTypeResolver.needsSandboxCsp(info.getFileName())) {
                headers.set("Content-Security-Policy", "sandbox");
            }
        }
        headers.set(HttpHeaders.ACCEPT_RANGES, "bytes");
        headers.setETag("\"" + info.getFileHash() + "\"");
        return headers;
    }

    private static ResponseEntity<InputStreamResource> rangeNotSatisfiable(long size) {
        return ResponseEntity.<InputStreamResource>status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                .header(HttpHeaders.CONTENT_RANGE, "bytes */" + size)
                .build();
    }

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException ignored) {
            // 关闭失败不影响已经要返回的错误
        }
    }

    public static final class BoundedInputStream extends InputStream {
        private final InputStream delegate;
        private long remaining;

        public BoundedInputStream(InputStream delegate, long limit) {
            this.delegate = delegate;
            this.remaining = limit;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int b = delegate.read();
            if (b >= 0) {
                remaining--;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int n = delegate.read(b, off, (int) Math.min(len, remaining));
            if (n > 0) {
                remaining -= n;
            }
            return n;
        }

        @Override
        public int available() throws IOException {
            return (int) Math.min(delegate.available(), remaining);
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }
}
