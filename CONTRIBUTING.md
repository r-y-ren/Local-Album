# Contributing to LocalAlbum

Thank you for your interest in contributing! This document outlines the process for contributing to the project.

## Development Setup

1. **Fork** the repository and clone it locally.
2. Open the project in a current stable **Android Studio** that can sync Android Gradle Plugin 9.5.
3. Wait for Gradle sync to complete.
4. Run `./gradlew assembleFullDebug assembleLiteDebug` to verify both editions.

### Prerequisites

- **JDK 17**
- **Android SDK 35** with NDK 27.0.12077973
- **CMake 3.22.1** (for native emutls shim)

### Model Files

Most on-device AI features need ONNX and TFLite files under [`app/src/main/assets/models/`](app/src/main/assets/models/). Those binaries are not in Git. After cloning, run [`scripts/download_models.sh`](scripts/download_models.sh). The PC companion’s semantic, scene, face, and speech slots are exported with [`scripts/export_pc_model_suite.py`](scripts/export_pc_model_suite.py). That export is for building the Release archive. The user-facing install is the archive itself; see the local-test section of the [companion guide](docs/PC_COMPANION_GUIDE.en.md) for running from the source tree. The [README model-files section](README.md#模型文件) describes both, and where photo data stays.

### Scope of Extensions

The supported extension path is an **in-tree capability Provider or built-in interactive extension**, registered through [`AppContainer`](app/src/main/java/com/renyxin/localalbum/AppContainer.kt). External APK/Dex loading remains hidden and experimental; do not add product documentation, UI, or tests that present it as a public end-user plugin API without an approved security design.

## Development Workflow

### Branch Naming

- `feature/<description>` — new features
- `fix/<description>` — bug fixes
- `refactor/<description>` — code improvements
- `docs/<description>` — documentation only

### Code Style

- **Kotlin** with KDoc comments for public APIs
- Follow existing patterns: sealed class polymorphism, Flow-based reactivity
- Use `Dispatchers.Default` or `InferenceDispatchers.cpuBound` for CPU-heavy work
- Avoid blocking the main thread

### Commit Messages

Follow [Conventional Commits](https://www.conventionalcommits.org/):

```
feat: add face clustering visualization
fix: resolve ONNX session leak on rotation
refactor: extract ProgressReporter interface
docs: update plugin API documentation
```

### Testing

The app is one module with `full` and `lite` product flavors, so test and assemble tasks are flavor-specific.

```bash
./gradlew testFullDebugUnitTest testLiteDebugUnitTest

# One test class, on the flavor that contains it
./gradlew testFullDebugUnitTest --tests "com.renyxin.localalbum.core.plugin.PluginRegistryTest"

# PC companion
PYTHONPATH=pc_scanner/src python3 -m pytest pc_scanner/tests -q
```

Write tests for:

- New DAO queries and Room migrations where schema changes are involved
- Capability Provider behavior and model input/output contracts
- Pipeline stage execution, cancellation, checkpoint invalidation, and failure isolation
- Data transformation, backup/import, and locale-sensitive serialization logic

### Pull Request Process

1. Ensure `./gradlew testFullDebugUnitTest testLiteDebugUnitTest` passes, and `pytest pc_scanner/tests` passes when you touch the companion
2. Ensure `./gradlew assembleFullDebug assembleLiteDebug` builds without errors
3. Update documentation if applicable
4. Add a changelog entry under `[Unreleased]` in `CHANGELOG.md`
5. Submit PR with a clear description of changes

## Architecture Guidelines

### Data Safety Rules

- Keep a complete index import inside one Room transaction; do not clear one table and commit before related tables are restored.
- Treat media paths, EXIF/GPS, OCR text, face embeddings, and semantic embeddings as sensitive data. Do not add them to logs, telemetry, fixtures, or public examples.
- Preserve or explicitly invalidate cached AI results when an index operation replaces a [`MediaEntity`](app/src/main/java/com/renyxin/localalbum/data/db/entity/MediaEntity.kt); checkpoint state must agree with persisted result fields.

### Adding a New Analysis Stage

1. Implement the `AnalysisStage` interface
2. Add a `when` branch mapping in `PluginAnalysisPipeline.create()` (or register a new `CapabilitySlot` + Provider)
3. Set correct `stageId`, `dependencies`, and `displayName`

### Adding a New Capability Provider

1. Implement the capability interface (e.g., `SceneProvider`)
2. Register in `AppContainer`'s `capabilityRegistry` initialization block (`CapabilityRegistryV2().apply { ... }`) with a unique provider ID
3. Add default activation logic if applicable

### Adding a New Model Runtime

1. Implement `ModelRuntime` interface
2. Add format mapping in `ModelRuntime.create()` factory method
3. Add tensor parsing logic in `TensorMetadataParser`

## Questions?

Open a [GitHub Discussion](https://github.com/r-y-ren/Local-Album/discussions) for questions, ideas, or general conversation.
