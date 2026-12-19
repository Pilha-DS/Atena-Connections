# Matriz de migração

Legenda de status: `preservar` = continua em Kotlin nesta fase; `base` =
existe em Rust na Fase 1; `futuro` = destino planejado.

## SDK

| Componente atual | Destino | Fase | Status | Observação |
| --- | --- | --- | --- | --- |
| `atena-sdk/core/.../Protocol.kt` — `Identifiers`, `sha256Hex`, `streamWins` | `atena-protocol` / `atena-consistency` | 2/5 | `base` | `Identifiers`, `sha256Hex` e `streamWins` delegam ao Rust (`RustProtocol`, `RustIntegrity`, bindings UniFFI); regra coberta por testes Rust e Kotlin |
| `atena-sdk/core/.../store/FileBlobStore.kt` | `atena-transfer` / `atena-storage` | 1/6 | `base` | `put` e `putStream` com hash incremental Rust, `open` streaming e limite; layout `blobs/<sha256>` preservado |
| `atena-sdk/core/.../integrity/RustProtocol.kt`, `RustBlockManifest.kt` | `atena-protocol` / `atena-transfer` | 2 | `base` | Wrappers internos sobre UniFFI; tipos gerados não vazam na API pública |
| `atena-sdk/core/.../integrity/BlockManifestInteropTest.kt` | vetores compartilhados | 2 | `base` | Manifesto `atena-block-manifest-v1` testado em Rust e Kotlin |
| `atena-sdk/core/.../store/FileStreamStore.kt` | `atena-storage` | 6 | `preservar` | Um JSON por stream; escrita atômica |
| `atena-sdk/core/.../store/AppStreams.kt` | `atena-storage` | 6 | `preservar` | Contrato atual permanece compatível |
| `atena-sdk/core/.../peer/PeerRoutes.kt` | `atena-transfer` + `atena-protocol` | 2 | streaming em `base` | PUT grava via `putStream` (limite de bytes) e GET responde via `respondOutputStream` em blocos de 64 KiB; rotas e JSON preservados |
| `atena-sdk/core/.../engine/EmbeddedRuntime.kt` | `atena-runtime` (decisões) | 6/7 | `preservar` | Ciclo de vida do app permanece no SDK |
| `atena-sdk/core/.../engine/SyncMethods.kt` | `atena-replication` | 5 | `preservar` | Mesmo contrato `/v1/apps` e `/api/v1/apps` |
| `atena-sdk/core/.../replication/AppReplication.kt` | `atena-replication` | 5 | `preservar` | Escolha de lane e convergência |
| `atena-sdk/core/.../replication/StreamConvergence.kt` | `atena-replication` | 5 | `base` (regra) | `streamWins` delega ao Rust (`atena-consistency`); coleta de remotos e aplicação permanecem em Kotlin |
| `atena-sdk/core/.../state/OperationalState.kt` e `EventDrivenCoordinator.kt` | `atena-runtime` | 6 | `preservar` | Estados `STOPPED/STANDBY/ACTIVE/WAITING` |
| `atena-sdk/core/.../network/NetworkPolicy.kt` | `atena-transport` | 6 | `preservar` | Wi-Fi/LAN por padrão |
| `atena-sdk/core/.../selection/*` | `atena-transport` | 6 | `preservar` | Pesos, histerese, cooldown e backoff |
| `atena-sdk/core/.../queue/DeliveryJournal.kt` | `atena-consistency` | 5/6 | `preservar` | Fila durável local |
| `atena-sdk/core/.../conflict/*` | `atena-conflict` | 5 | `preservar` | Níveis `MINIMAL/STANDARD/ENHANCED/ADVANCED` |
| `atena-sdk/core/.../security/*` | `atena-security` | 3 | `base` (validação) | `EnvelopeValidator` delega ao Rust; perfis e escrita segura permanecem no cliente |
| `atena-sdk/security/.../CryptoPrimitives.kt` | `atena-security` | 3 | `base` | Ed25519, X25519/HPKE, HKDF, AES-GCM, Argon2id e JSON canônico delegam ao Rust via `RustSecurity`; BouncyCastle permanece como oráculo nos testes; formatos preservados |
| `atena-sdk/security/.../Keyring.kt`, `Vault.kt`, `Identity.kt` | `atena-security` | 3 | `preservar` | Chaves protegidas pela plataforma; usam as primitivas nativas via `CryptoPrimitives` |
| `atena-sdk/security/.../RotationCoordinator.kt` | `atena-security` | 3 | `preservar` | Intenção persistida + confirmação |
| `atena-sdk/core/.../AtenaSync.kt` | fachada Kotlin | — | `preservar` | API pública estabilizada; delega ao Core |
| `atena-sdk/jvm` e `atena-sdk/android` | integração de plataforma | — | `preservar` | mDNS/NSD, fatos de rede, protetores de chave |

## Atena Sync

| Componente atual | Destino | Fase | Status | Observação |
| --- | --- | --- | --- | --- |
| `atena-sync/shared/.../AppReplication.kt` | `atena-replication` | 5 | `preservar` | Já delega ao SDK |
| `atena-sync/shared/.../AppStreamsApi.kt` | `atena-transfer` / `atena-storage` | 2/6 | streaming em `base` | Upload de blob grava via `BlobStore.putStream` com limite e rejeição de corpo vazio; download já usa `respondFile` |
| `atena-sync/shared/.../TransferFrames.kt` | `atena-transfer` | 4 | `preservar` | Frames v2 atuais preservados |
| `atena-sync/shared/.../TransferStateStore.kt` | `atena-transfer` / `atena-consistency` | 4/5 | `preservar` | JSON atômico; `ByteRange` e estados duráveis |
| `atena-sync/shared/.../RelayClipboard.kt` | `atena-transfer` | 4 | `preservar` | Blocos de 128 KiB; catch-up por intervalos |
| `atena-sync/shared/.../StreamReplicationTracker.kt` | `atena-consistency` | 5 | `preservar` | Estado por destino LAN/hub |
| `atena-sync/shared/.../ConnectionManager.kt` | `atena-transport` | 6 | `preservar` | Escada LAN/AP/hub |
| `atena-sync/shared/.../TransportCatalog.kt` | `atena-transport` | 6 | `preservar` | Taxonomia de transportes |
| `atena-sync/shared/.../SyncSecurity.kt` | `atena-security` | 3 | `preservar` | Canal de trânsito distinto de chave de conteúdo |
| `atena-sync/shared/.../PairingService.kt` | `atena-security` | 3 | `preservar` | Pareamento local |
| `atena-sync/src/main/.../BlobStore.kt` | `atena-transfer` / `atena-storage` | 2/6 | `base` (streaming) | `putStream` limitado em bytes, rejeição de vazio e limpeza de `.part`; `verify` com SHA-256 em 64 KiB |
| `atena-sync/src/main/.../SyncOrchestrator.kt` | `atena-replication` | 5/7 | `preservar` | Orquestra pares e hub |
| `atena-sync/src/main/.../HttpApi.kt` | `atena-protocol` / `atena-transport` | 2/7 | `preservar` | Contrato local/loopback |
| `atena-sync/src/main/.../Database.kt` | `atena-storage` | 6 | `preservar` | SQLite; migração exige compatibilidade |
| `atena-sync/src/main/.../ApManager.kt` | integração SO | — | `preservar` | hostapd/dnsmasq/iw/iptables |
| `atena-sync/shared/.../ApCredentials.kt` | `atena-security` | 3 | `preservar` | Derivação HKDF/HMAC atual |
| `atena-sync/android/app/src/main/...` | integração Android | — | `preservar` | Foreground service, NSD, MediaStore, clipboard |
| `atena-sync/linux-arch-kde/app/...` | UI Compose | — | `preservar` | Dashboard, telas e widget |
| Cópias de arquivos entre `atena-sync/src/main` e `android/app/src/main` | remover duplicação | 7 | `futuro` | 25 arquivos homônimos; uma cópia idêntica de `ClipboardSync.kt` |

## Atena Hub

| Componente atual | Destino | Fase | Status | Observação |
| --- | --- | --- | --- | --- |
| `atena-hub/.../Protocol.kt` | `atena-protocol` | 2 | `futuro` | Duplica `Identifiers` e `sha256Hex` do SDK; Hub ainda não depende do SDK neste ciclo |
| `atena-hub/.../SecurityRules.kt` | `atena-security` | 3 | `futuro` | Duplica validação de perfil/envelope v2 do SDK |
| `atena-hub/.../Models.kt` | `atena-protocol` | 2 | `futuro` | Modelos JSON do protocolo |
| `atena-hub/.../AppStreamService.kt` | `atena-storage` / `atena-replication` | 5/6 | `preservar` | Regras LWW/409; banco atual preservado |
| `atena-hub/.../BlobStore.kt` | `atena-transfer` / `atena-storage` | 2/6 | `preservar` | Já grava em temporário e faz streaming |
| `atena-hub/.../Database.kt` | `atena-storage` | 6/8 | `preservar` | SQLite e tabelas atuais |
| `atena-hub/.../Account.kt`, `AuthApi.kt`, `Admin.kt`, `Web.kt` | backend/administração | 8 | `preservar` | Contas, painel e HTML |
| `atena-hub/.../SecurityApi.kt` | `atena-security` | 3/8 | `preservar` | Autoridade, registros opacos, 2FA e cofre |
| `atena-hub/.../PresenceApi.kt`, `RelaySockets.kt` | `atena-transport` | 6/8 | `preservar` | Presença, rendezvous e relay |
| `atena-hub/.../SyncService.kt`, `Agenda*`, `NotesApi.kt`, `Store*` | `atena-replication` | 8 | `preservar` | Streams legados e store universal |
| Migração do Ktor para Rust | decisão futura | 8 | `futuro` | Depende de benchmarks e validação das fases anteriores |

## Formatos e dados preservados nesta fase

- Hash SHA-256 em hexadecimal minúsculo, 64 caracteres.
- Layout de blobs do SDK: `<root>/blobs/<sha256>` e índice em `index.json`.
- Layout de streams do SDK: `<root>/streams/<appId>/<atenaId>.json`.
- JSON do protocolo v1 e envelope v2: nenhuma alteração nesta fase.
- Vetores criptográficos: `tests/vectors/security-v1.json` (X25519, AES-256-GCM,
  Argon2id e JSON canônico), validados em Rust e no SDK contra o oráculo
  BouncyCastle.
- Regra de convergência: `(updatedAt, originDeviceId)` preservada, com ordem
  lexicográfica UTF-16 equivalente entre Kotlin e Rust.
- SQLite do Sync e do Hub: nenhuma migração nesta fase.
