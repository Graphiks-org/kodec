# kodec

[![Kotlin](https://img.shields.io/badge/Kotlin-2.4.20-purple?logo=kotlin)](https://kotlinlang.org)
[![Java](https://img.shields.io/badge/JDK-25-red?logo=openjdk)](https://openjdk.org)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![Project: Planning](https://img.shields.io/badge/Status-Planning-blue)](https://github.com)

---

**kodec** is an image codec library for Kotlin Multiplatform: it reads, inspects and writes images. It supports the PNG, JPEG, WebP, GIF, BMP, ICO and WBMP formats. The library lives in the `:kodec` Gradle module, built with Kotlin 2.4.20 on a JDK 25 toolchain, and exposes kotlinx-io as an API dependency. The project is under construction: nothing is published yet and the API is not stable.

---

## 🛠️ Development Commands

### Build the library

```bash
./gradlew :kodec:build
```

### Run the JVM tests

```bash
./gradlew :kodec:jvmTest
```

---

## 🤝 Contributing

Contributions are welcome! See the [Contributing Guide](CONTRIBUTING.md).
