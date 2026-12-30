![](assets/icon.png)
# Bilibili Music Extension for Echo

A music and audio extension for [Echo](https://github.com/brahmkshatriya/echo), streaming audio, music videos, collections, and synchronized CC subtitle lyrics directly from Bilibili.

Built directly against Bilibili's official public Web API (`api.bilibili.com`) with WBI signing.

## Development
Built with the [Echo extension template](https://github.com/brahmkshatriya/echo-extension-template)
as a Kotlin/Wasm package (`.ewasm`). Requires JDK 21.

```bash
./gradlew wasmWasiWasmtimeTest echoCheck echoPackage
```
The package is written to `build/echo/`.

## License
Apache-2.0
