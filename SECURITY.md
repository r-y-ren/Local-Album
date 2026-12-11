# Security Policy

## Supported Versions

| Version     | Supported                         |
| ----------- | --------------------------------- |
| 0.4.0-rc.1  | :white_check_mark: pre-release    |
| 0.3.x       | :white_check_mark:                |
| < 0.3       | :x:                               |

## Reporting a Vulnerability

If you discover a security vulnerability within LocalAlbum, please **do not** file a public issue. Instead, send an email to the project maintainers.

We take all security reports seriously and will respond within **48 hours** with:

- Acknowledgment of the report
- An initial assessment of severity
- An estimated timeline for a fix

Once a fix is prepared, we will:

1. Release a patch version
2. Credit the reporter (unless anonymity is requested)
3. Publish a security advisory

## Scope

The following are considered in-scope for security reports:

- Remote code execution vectors
- Data leakage or privacy bypasses
- SQL injection (via FTS4 queries)
- Path traversal in file operations
- Unsafe handling of model packages or hidden experimental plugin loading
- Authentication/authorization bypass

## Data handled by the app

The local index can contain media paths, EXIF/GPS metadata, OCR text, face embeddings, semantic embeddings, thumbnails, and model state. JSON exports can include media records, FTS entries, face records, and embeddings. Treat these files as sensitive and do not share them publicly.

## Experimental extension boundary

External APK/Dex plugin loading is hidden and experimental, and is **not** a supported end-user extension mechanism. Do not import plugin APKs from untrusted sources. If you find a path that enables, bypasses, or escalates the experimental loader, report it as a security issue.

## Best Practices for Users

- Indexing and AI run on the phone, or on a PC companion you start yourself. The phone client accepts loopback, `.local` / `.lan`, RFC1918, and `100.64.0.0/10` private-tunnel addresses, and rejects public hosts.
- Photos and videos stay on the phone or on storage you mount. They are not uploaded to a public service. Model weights move only when you run a documented download or export script, or when the phone fetches a text-companion package from that private companion.
- Protect JSON exports and imported model files as private data.
- The app requests media access to index user-selected local media and an optional notification permission to display long-running scan progress.
- Model files (ONNX/TFLite/PyTorch) are executed locally through the bundled runtimes; download models only from the documented project source.
