package com.example.video_app;

import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

@RestController
@RequestMapping("/api/videos")
public class VideoController {

    private final Path uploadDir = Paths.get("uploads");

    public VideoController() throws IOException {
        Files.createDirectories(uploadDir);
    }

    @PostMapping("/upload")
    public ResponseEntity<Map<String, String>> uploadVideo(@RequestParam("file") MultipartFile file) {
        if (file == null || file.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Please select a video file."));
        }

        String contentType = file.getContentType();
        if (contentType == null || !contentType.startsWith("video/")) {
            return ResponseEntity.badRequest().body(Map.of("error", "Only video files are allowed."));
        }

        try {
            String originalName = file.getOriginalFilename() == null ? "video.mp4" : file.getOriginalFilename();
            String safeName = Paths.get(originalName).getFileName().toString()
                    .replaceAll("[^a-zA-Z0-9._-]", "_");
            String storedName = System.currentTimeMillis() + "_" + safeName;

            Path target = resolveSafeFile(storedName);
            if (target == null) {
                return ResponseEntity.badRequest().body(Map.of("error", "Invalid file name."));
            }

            try (InputStream inputStream = file.getInputStream()) {
                Files.copy(inputStream, target, StandardCopyOption.REPLACE_EXISTING);
            }

            return ResponseEntity.ok(Map.of(
                    "message", "Upload successful.",
                    "fileName", storedName
            ));
        } catch (IOException e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Failed to save video: " + e.getMessage()));
        }
    }

    @GetMapping
    public List<String> listVideos() throws IOException {
        if (!Files.exists(uploadDir)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(uploadDir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .map(path -> path.getFileName().toString())
                    .sorted(Comparator.reverseOrder())
                    .toList();
        }
    }

    @GetMapping("/{fileName}")
    public ResponseEntity<Resource> streamVideo(
            @PathVariable String fileName,
            @RequestHeader(value = "Range", required = false) String rangeHeader
    ) throws IOException {
        Path filePath = resolveSafeFile(fileName);
        if (filePath == null || !Files.isRegularFile(filePath)) {
            return ResponseEntity.notFound().build();
        }

        long fileLength = Files.size(filePath);
        MediaType mediaType = MediaTypeFactory.getMediaType(fileName)
                .orElse(MediaType.APPLICATION_OCTET_STREAM);
                if (rangeHeader == null || !rangeHeader.startsWith("bytes=")) {
            InputStreamResource resource = new InputStreamResource(Files.newInputStream(filePath));
            return ResponseEntity.ok()
                    .contentType(mediaType)
                    .contentLength(fileLength)
                    .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .body(resource);
        }

        String[] ranges = rangeHeader.substring("bytes=".length()).split("-", 2);
        long start = 0;
        long end = fileLength - 1;

        try {
            if (!ranges[0].isEmpty()) {
                start = Long.parseLong(ranges[0]);
            }
            if (ranges.length > 1 && !ranges[1].isEmpty()) {
                end = Long.parseLong(ranges[1]);
            }
        } catch (NumberFormatException e) {
            return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE).build();
        }

        boolean invalidStart = start < 0;
        boolean invalidOrder = start > end;
        boolean invalidEnd = end >= fileLength;
        if (invalidStart || invalidOrder || invalidEnd) {
            return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE).build();
        }

        long contentLength = end - start + 1;
        InputStream inputStream = Files.newInputStream(filePath);
        long skipped = inputStream.skip(start);
        if (skipped < start) {
            inputStream.close();
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }

        InputStream boundedStream = new InputStream() {
            private long remaining = contentLength;

            @Override
            public int read() throws IOException {
                if (remaining <= 0) {
                    return -1;
                }
                int data = inputStream.read();
                if (data != -1) {
                    remaining--;
                }
                return data;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (remaining <= 0) {
                    return -1;
                }
                int toRead = (int) Math.min(len, remaining);
                int readCount = inputStream.read(b, off, toRead);
                if (readCount != -1) {
                    remaining -= readCount;
                }
                return readCount;
            }

            @Override
            public void close() throws IOException {
                inputStream.close();
            }
        };

        return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                .contentType(mediaType)
                .contentLength(contentLength)
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + fileLength)
                .body(new InputStreamResource(boundedStream));
    }

    @DeleteMapping("/{fileName}")
    public ResponseEntity<Map<String, String>> deleteVideo(@PathVariable String fileName) throws IOException {
        Path filePath = resolveSafeFile(fileName);
        if (filePath == null || !Files.exists(filePath)) {
            return ResponseEntity.notFound().build();
        }
        Files.delete(filePath);
        return ResponseEntity.ok(Map.of("message", "Deleted successfully."));
    }

    private Path resolveSafeFile(String fileName) {
        if (fileName == null) {
            return null;
        }
        if (fileName.contains("..")) {
            return null;
        }
        if (fileName.contains("/")) {
            return null;
        }
        if (fileName.contains("\\")) {
            return null;
        }
        Path base = uploadDir.toAbsolutePath().normalize();
        Path resolved = base.resolve(fileName).normalize();
        if (!resolved.startsWith(base)) {
            return null;
        }
        return resolved;
    }
}