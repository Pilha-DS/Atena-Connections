# Atena Core

Núcleo modular em Rust da infraestrutura compartilhada do ecossistema Atena
Connections. Ele entrega hash SHA-256 incremental/streaming (Fase 1),
validação dos identificadores do protocolo v1 e manifesto de blocos versionado
(Fase 2), primitivas de segurança (Fase 3) e a regra determinística de
convergência `streamWins` (início da Fase 5), consumidos pelo `atena-sdk` via
UniFFI/JNA.

## Requisitos

| Ferramenta | Para quê |
| --- | --- |
| Rust stable (toolchain atual `1.100.1`) | Compilar o workspace |
| JDK 21 e Gradle wrapper do SDK | Compilar e testar a integração Kotlin |
| Android SDK/NDK 28.x ou superior | Opcional, para cross-compile Android |
| Alvo Rust `aarch64-linux-android` e `x86_64-linux-android` | Opcional, para bibliotecas Android |

## Estrutura

```text
atena-core/
├── Cargo.toml
├── Cargo.lock
├── crates/
│   ├── atena-core/            # fachada UniFFI (cdylib + rlib)
│   ├── atena-consistency/     # regra de convergência streamWins
│   ├── atena-protocol/        # identificadores e validação do protocolo v1
│   ├── atena-security/        # Ed25519, X25519/HPKE, HKDF, AES-GCM, Argon2id, JSON canônico e envelope v2
│   ├── atena-transfer/        # SHA-256, integridade e manifesto de blocos
│   └── atena-uniffi-bindgen/  # gerador dos bindings Kotlin
├── bindings/kotlin/           # gerado pelo build, não versionado
├── tests/vectors/             # vetores compartilhados Kotlin/Rust
└── docs/                      # arquitetura, migração, compatibilidade e bindings
```

Crates das fases seguintes (storage, transporte, runtime, replicação,
conflitos e o restante de consistência) somente serão criadas quando tiverem
responsabilidade implementada.

## Comandos

```bash
cd atena-core && cargo fmt --all -- --check
```

```bash
cd atena-core && cargo clippy --workspace --all-targets -- -D warnings
```

```bash
cd atena-core && cargo test --workspace
```

```bash
cd atena-core && cargo bench -p atena-transfer --bench blocks
```

Integração Kotlin e testes do SDK:

```bash
cd atena-sdk && ./gradlew :security:test :core:test
```

## Limitações desta fase

- O Core expõe hash SHA-256, identificadores do protocolo v1, manifesto de
  blocos, primitivas criptográficas, validação de envelope v2 e `streamWins`;
  identidade/keyring/vault, filas, transportes, runtime, replicação e conflitos
  continuam em Kotlin conforme a matriz.
- O SDK e, por delegação, o Sync consomem o Core; o Hub ainda mantém a cópia
  local independente porque o build Docker não depende do SDK.
- A validação Android cobre build, cross-compile e artefato; teste em
  dispositivo depende de aparelho ou emulador.
- Features Cargo `embedded`, `sync` e `hub` serão adicionadas quando houver
  módulos opcionais reais.

## Documentação

- [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md)
- [`docs/MIGRATION.md`](docs/MIGRATION.md)
- [`docs/MIGRATION-MATRIX.md`](docs/MIGRATION-MATRIX.md)
- [`docs/COMPATIBILITY.md`](docs/COMPATIBILITY.md)
- [`docs/BINDINGS.md`](docs/BINDINGS.md)
- [`docs/BENCHMARKS.md`](docs/BENCHMARKS.md)

## Licença

GNU GPL v3.0, a mesma do monorepo. Veja [`../LICENSE`](../LICENSE).
