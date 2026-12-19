# Bindings Kotlin/Rust

## Abordagem

- Geração: UniFFI `0.33.0` com `uniffi::setup_scaffolding!()` no crate
  `atena-core`.
- Runtime Kotlin: JNA `5.17.0`.
- Geração executada por um crate interno (`atena-uniffi-bindgen`), sem exigir
  `uniffi-bindgen` global no PATH. O binário de bindgen é compilado em perfil
  de desenvolvimento; apenas `libatena_core.so` é compilado em release.
- Pacote Kotlin gerado: `com.openappslabs.atena.core.generated`.
- Wrappers internos do SDK: `com.openappslabs.atena.sdk.integrity` (integridade,
  protocolo e manifesto) e `com.openappslabs.atena.security.RustSecurity`
  (adaptador de buffers e erros de segurança), que escondem os tipos gerados e
  convertem erros para tipos Kotlin internos.
- Parâmetros de bytes em Rust usam `&[u8]`, que o UniFFI mapeia para um
  `ByteBuffer` direto no Kotlin. O wrapper de integridade copia cada bloco de
  até 64 KiB para um buffer direto reutilizável e passa o buffer sem cópia
  adicional pela JNA; as primitivas de segurança alocam um buffer direto por
  operação (payloads pequenos: chaves, tags, nonces e mensagens).

## Fluxo de build

1. Gradle invoca `cargo build --release -p atena-core` dentro de `atena-core/`.
2. Gradle executa o binário de bindgen apontando para a biblioteca dinâmica
   compilada e gera o arquivo Kotlin em `atena-core/bindings/kotlin/`.
3. O source set de `:security` inclui `atena-core/bindings/kotlin`; `:core`
   depende de `:security` por `api` e herda os bindings.
4. Kotlin compila contra JNA `compileOnly`; os módulos de plataforma fornecem o
   runtime JNA.
5. Testes de `:security` e `:core` usam JNA em runtime e `jna.library.path`
   apontando para `atena-core/target/release`.

Arquivos gerados e `target/` não são versionados.

## Carregamento da biblioteca nativa

| Plataforma | Biblioteca | Empacotamento |
| --- | --- | --- |
| Linux x86_64 (JVM) | `libatena_core.so` | Recurso na classpath do JAR `atena-sdk-jvm` em `linux-x86-64/`; JNA extrai e carrega |
| Android arm64-v8a | `libatena_core.so` | `jniLibs` do AAR `atena-sdk-android` |
| Android x86_64 | `libatena_core.so` | `jniLibs` do AAR `atena-sdk-android` |

`libjnidispatch.so` vem do runtime JNA empacotado pela plataforma. Em Android é
necessário usar o artefato AAR do JNA para que as bibliotecas nativas do
dispatcher sejam empacotadas por ABI.

## Regras de fronteira

- Nunca passar arquivo completo por parâmetro FFI. Operações de arquivo usam
  stream incremental por blocos de 64 KiB.
- Thread principal não bloqueia: o wrapper oferece `Dispatchers.IO` para
  operações de arquivo e o hasher incremental pode ser alimentado pelo chamador
  dentro de IO.
- Erros Rust não atravessam como pânico: funções validam entrada e devolvem erro
  tipado; UniFFI converte para exceção Kotlin e o wrapper traduz.
- Memória: objetos UniFFI são liberados ao sair de escopo; o wrapper não guarda
  referências além do necessário.
- Operações de alto nível: hash incremental/arquivo, identificadores, manifesto
  de blocos, primitivas criptográficas, validação de envelope v2 e `streamWins`.
  O hasher incremental recebe blocos limitados, não chamadas por byte.
- O `ByteBuffer` direto reutilizado pertence a uma instância de hasher e não é
  compartilhado entre threads; cada operação cria seu próprio hasher.
- `unsafe` não é usado nesta fase.

## API Rust exportada

- `Sha256Hasher`: construtor, `update(data: &[u8])`, `finish() -> String`.
- `sha256_hex(data: &[u8]) -> String`.
- `sha256_file(path: String) -> String`.
- `verify_file_sha256(path: String, expected_hex: String) -> bool`.
- Protocolo v1: `is_valid_app_id`, `is_valid_atena_id`, `is_valid_contract`,
  `is_valid_blob_name`.
- Blocos: `default_block_size`, `build_block_manifest(path, block_size)`,
  `block_manifest_to_json`, `block_manifest_from_json`,
  `verify_file_block_manifest` e `verify_file_block_manifest_json`.
- Tipos UniFFI: `BlockManifest` e `BlockDescriptor` (`format`, `version`,
  `sha256`, `size`, `blockSize`, `blockCount`, `blocks`), `HpkeSealed` e
  `HpkeExport`.
- Segurança: `ed25519_generate`, `ed25519_public_key`, `ed25519_sign`,
  `ed25519_verify`, `x25519_generate`, `x25519_public_key`, `hpke_seal_base`,
  `hpke_open_base`, `hpke_seal_auth`, `hpke_open_auth`,
  `hpke_seal_auth_export`, `hpke_open_auth_export`, `hkdf_sha256`,
  `aes_gcm_seal`, `aes_gcm_open`, `argon2id_derive`, `canonical_json`,
  `envelope_is_v2` e `validate_incoming_envelope`.
- Consistência: `stream_wins(incoming_updated, incoming_origin,
  stored_updated, stored_origin)`.
- Erros: `AtenaCoreError` com variantes de entrada inválida, estado finalizado,
  bloco inválido, manifesto inválido, falha de segurança e I/O.

## Wrappers Kotlin internos

- `com.openappslabs.atena.sdk.integrity.RustProtocol`: valida identificadores
  delegando ao Core; `Identifiers` do SDK e do Sync continuam com a mesma API.
- `com.openappslabs.atena.sdk.integrity.RustBlockManifest`: expõe
  `build`, `buildBytes`, `toJson`, `fromJson`, `verify` e `defaultBlockSize`
  com tipos Kotlin (`Long`/`Int`) e operações bloqueantes ou em
  `Dispatchers.IO`.
- `com.openappslabs.atena.security.RustSecurity`: converte `ByteArray` para
  `ByteBuffer` direto e traduz `AtenaCoreException` em `AtenaSecurityException`;
  `CryptoPrimitives`, `CanonicalJson` e `EnvelopeValidator` mantêm as APIs
  públicas existentes.
- `com.openappslabs.atena.sdk.streamWins`: delegação direta a `stream_wins` do
  Core, preservando a assinatura Kotlin.
- Os tipos gerados em `com.openappslabs.atena.core.generated` são detalhe
  interno; aplicações continuam usando apenas a API pública do SDK.

## Validação

- Linux: `cargo test --workspace`, testes `:core:test`, execução real do
  `FileBlobStore` e benchmark.
- Android: compilar `.so` com NDK para `arm64-v8a` e `x86_64`, montar o AAR e
  conferir as bibliotecas nativas. Execução em dispositivo depende de aparelho
  ou emulador disponível.
- Futuras plataformas só entram quando houver build e validação reais.
