# Compatibilidade

## Versões observadas

| Peça | Versão / commit | Branch | Observação |
| --- | --- | --- | --- |
| Monorepo | `7f1c279` | `main` | Dois commits locais à frente de `origin/main` |
| `atena-sdk` | `0.2.0` | versionado no monorepo | Módulos `security`, `core`, `jvm`, `android` |
| `atena-sync` | `0.2.0`, commit `caa5652` | `main` dois commits à frente de `origin/main` (`31d357e`) | Submódulo aponta para o mesmo commit local |
| `atena-hub` | `3.0.0`, commit `e40116a` | `main` alinhada a `origin/main` | Submódulo alinhado ao monorepo |
| Kotlin | `2.2.21` | — | Plugins JVM, Android e serialization |
| Ktor | `3.0.3` | — | SDK, Sync e Hub |
| kotlinx.serialization | `1.7.3` | — | SDK, Sync e Hub |
| Gradle | `8.13` | — | Wrapper do SDK |
| JDK | `21.0.13.1` | — | SDK e consumidores usam toolchain 21 |
| Rust / Cargo | `1.100.1` | — | Toolchain disponível no ambiente |
| Android SDK | API 35 no SDK; NDK 28.x/30.x instalados | — | Sem dispositivo/emulador para execução |

Consumidores locais usam `com.openappslabs.atena:atena-sdk-{core,jvm,android,security}:0.2.0`.

## Contratos que não podem quebrar

- Rotas `/v1/apps` no Sync/Embedded e `/api/v1/apps` no Hub, com os mesmos
  payloads JSON.
- Regra LWW: maior `updatedAt`; empate pelo maior `originDeviceId`
  lexicográfico (UTF-16), regra `stream_wins` compartilhada em Rust.
- Identificadores: `app_id`, `atena_id`, `contract`, `blobName` e limites de
  tamanho.
- Hash SHA-256 em hexadecimal minúsculo de 64 caracteres, usado em ETag de
  blob, conteúdo endereçado e verificação de integridade.
- Snapshot opaco em `data`, com teto `ATENA_MAX_SNAPSHOT_KB` e blob com teto
  `ATENA_MAX_BLOB_MB`.
- Envelope seguro v2: `format = atena-envelope-v2`, `version >= 2`, suíte
  `X25519-HKDF-SHA256-AES256GCM`, campos obrigatórios e validação sem
  descriptografia no servidor.
- Regras de segurança: uma vez `SECURE`, push em `LEGACY` ou envelope malformado
  é recusado; perfis `LEGACY`, `MIGRATING`, `SECURE`.
- Formato persistido do SDK: um JSON por stream em
  `streams/<appId>/<atenaId>.json`, índice de blobs em `blobs/index.json` e
  bytes em `blobs/<sha256>`.
- Formatos persistidos do Sync e do Hub: SQLite e JSONs atuais, incluindo
  `pending_transfers`/`TransferStateStore`, `app_streams`, `app_blobs`,
  `security_*`, cofres e registros assinados.
- Formato de senha do Hub: `pbkdf2_sha256$<iteracoes>$<salt base64>$<hash base64>`.

## Formatos criptográficos preservados

- Ed25519 e X25519 em pares independentes.
- HPKE RFC 9180 `DHKEM(X25519, HKDF-SHA256)`, HKDF-SHA256 e AES-256-GCM.
- HKDF com `info` rotulado `atena/v2/<domínio>`.
- AES-256-GCM para conteúdo e envelopes.
- Argon2id apenas para passphrase de baixa entropia.
- JSON canônico em UTF-8 para assinatura e AAD.
- Nonce de 96 bits: prefixo aleatório de 8 bytes mais contador monotônico de 4
  bytes.
- Chaves privadas protegidas por Android Keystore ou protetor nativo `0600`.

## Compatibilidade Kotlin/Rust nesta fase

O hash Rust deve produzir exatamente a mesma saída que
`MessageDigest.getInstance("SHA-256")` e
`CryptoPrimitives.Encoding.sha256Hex`:

```text
sha256("")    = e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855
sha256("abc") = ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad
```

Os vetores compartilhados ficam em `atena-core/tests/vectors/sha256-v1.json` e
são consumidos pelos testes Rust e Kotlin.

Na Fase 2, a mesma regra vale para os identificadores do protocolo v1
(`atena-core/tests/vectors/identifiers-v1.json`) e para o manifesto de blocos
versionado `atena-block-manifest-v1` (`tests/vectors/block-manifest-v1.json`):

- `app_id`, `atena_id`, `contract` e `blobName` têm exatamente as mesmas
  classes de caracteres e limites de tamanho em Rust e Kotlin.
- O manifesto de blocos v1 usa JSON camelCase (`blockSize`, `blockCount`,
  `blocks`), SHA-256 em hexadecimal minúsculo e divisão fixa por manifesto; o
  bloco padrão é 1 MiB, mas cada manifesto registra seu próprio `blockSize`.
- Uploads e downloads de blob nas rotas do SDK e do Sync usam streaming com
  buffer fixo de 64 KiB; os limites de tamanho (`maxBlobBytes`/
  `ATENA_MAX_BLOB_MB`) e os códigos HTTP (400 vazio, 413 grande demais)
  permanecem os mesmos. O layout em disco e os metadados JSON não mudaram.

Na Fase 3, o `atena-security` preserva os mesmos algoritmos, rótulos `info`,
AADs e formatos do Security Core Kotlin:

- Ed25519: mesmas chaves, assinaturas de 64 bytes e verificação estrita.
- X25519 e HPKE RFC 9180 (`DHKEM(X25519, HKDF-SHA256)` + `HKDF-SHA256` +
  `AES-256-GCM`), modos base e autenticado, inclusive exportação de chave de
  canal; interoperabilidade validada nos dois sentidos com BouncyCastle.
- HKDF-SHA256, AES-256-GCM com nonce de 96 bits e tag de 128 bits.
- Argon2id com versão 1.3, memória, iterações, paralelismo e segredo de
  recuperação idênticos.
- JSON canônico com chaves ordenadas (UTF-16 lexicográfico), sem espaços
  insignificantes e arrays preservados.
- `security-v1.json` em `tests/vectors/` é consumido pelos testes Rust e
  Kotlin; `BouncyCastleOracleTest` valida as primitivas nativas contra o
  BouncyCastle.

Na Fase 5 inicial, `streamWins` foi extraído para `atena-consistency` com a
mesma semântica: relógio maior vence; no empate, vence a origem não vazia
lexicograficamente maior (ordem UTF-16 equivalente à de Kotlin). Versões
idênticas não vencem, mantendo pulls repetidos idempotentes.

## Limites de compatibilidade desta fase

- O Core Rust é usado pelo SDK e, por delegação do SDK, pelo Sync; o Hub
  ainda mantém a cópia local independente de `Identifiers`, `sha256Hex` e
  `SecurityRules` porque o build Docker não depende do SDK.
- `FileBlobStore.put` e `putStream` usam Rust para o hash; `open` faz leitura
  streaming. `FileBlobStore.read` continua existindo para compatibilidade com
  chamadores antigos e carrega o blob em memória.
- `BlobBytes` ganhou `putStream`/`open` com fallback padrão para implementações
  customizadas, preservando o contrato anterior de `put`/`read`.
- As cópias de `BlobStore` do Sync (daemon Linux e app Android) mantêm o mesmo
  contrato de streaming, limite e rejeição de corpo vazio; a deduplicação dos
  arquivos entre as duas cópias fica para a Fase 7.
- Não há validação de execução Android nesta fase sem aparelho/emulador.
