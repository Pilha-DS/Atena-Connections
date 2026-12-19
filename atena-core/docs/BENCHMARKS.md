# Benchmarks

## Ambiente

Medições realizadas em 2026-12-17 (UTC):

- Sistema: Linux 7.3.6-arch1-2, x86_64.
- CPU: 13th Gen Intel(R) Core(TM) i9-13900H (20 CPUs lógicas).
- Memória total: 31 GiB.
- Rust: `rustc 1.100.1`, `cargo 1.100.1`.
- JDK: OpenJDK `21.0.13.1`.
- Gradle: `8.13`.

## Metodologia

- Rust: Criterion em `atena-transfer` (`cargo bench -p atena-transfer`), com
  `sha256_hex` em memória, hasher incremental em blocos de 64 KiB e
  `sha256_file` de 10 MiB lendo em buffer fixo de 64 KiB.
- Kotlin/Rust: harness
  `atena-sdk/core/src/test/kotlin/com/openappslabs/atena/sdk/integrity/Sha256Benchmark.kt`,
  executado em processo Java separado para cada modo:
  `kotlin-memory`, `rust-direct`, `rust-incremental`, `kotlin-file` e
  `rust-file`.
- Tamanhos: 1 KiB, 100 KiB, 1 MiB, 10 MiB e 100 MiB.
- Métricas: throughput em MiB/s, tempo médio por operação e pico de RSS via
  `VmHWM` de `/proc/self/status` (o utilitário `/usr/bin/time -v` não está
  instalado neste ambiente).
- Cada processo faz aquecimento antes de medir; o harness Kotlin não fixa CPU,
  afinidade nem isola o processo de outros serviços do sistema.
- O benchmark cobre apenas hash SHA-256, não transferência de rede, protocolo
  completo ou consumo de bateria. Resultados de Android não foram medidos nesta
  fase.

## Resultados Rust (Criterion)

| Operação | Tamanho | Tempo médio | Throughput aproximado |
|---|---:|---:|---:|
| `sha256_hex` (memória) | 1 KiB | 2.184 µs | 447 MiB/s |
| `sha256_hex` (memória) | 100 KiB | 208.2 µs | 469 MiB/s |
| `sha256_hex` (memória) | 1 MiB | 2.734 ms | 366 MiB/s |
| `sha256_hex` (memória) | 10 MiB | 20.10 ms | 497 MiB/s |
| `sha256_hex` (memória) | 100 MiB | 265.96 ms | 376 MiB/s |
| `Sha256Hasher` incremental (blocos de 64 KiB) | 1 KiB | 2.431 µs | 402 MiB/s |
| `Sha256Hasher` incremental (blocos de 64 KiB) | 100 KiB | 268.5 µs | 364 MiB/s |
| `Sha256Hasher` incremental (blocos de 64 KiB) | 1 MiB | 2.086 ms | 479 MiB/s |
| `Sha256Hasher` incremental (blocos de 64 KiB) | 10 MiB | 22.60 ms | 442 MiB/s |
| `sha256_file` (buffer de 64 KiB) | 10 MiB | 32.08 ms | 312 MiB/s |

## Resultados Kotlin vs Rust (harness JVM)

Tempo médio por operação (`ns_per_op`) e throughput em MiB/s:

| Modo | 1 KiB | 100 KiB | 1 MiB | 10 MiB | 100 MiB |
|---|---:|---:|---:|---:|---:|
| `kotlin-memory` | 16.6 µs / 58.8 MiB/s | 254.5 µs / 384 MiB/s | 1.84 ms / 542 MiB/s | 19.16 ms / 522 MiB/s | 263.2 ms / 380 MiB/s |
| `rust-direct` | 49.7 µs / 19.6 MiB/s | 306.6 µs / 319 MiB/s | 4.12 ms / 243 MiB/s | 30.74 ms / 325 MiB/s | 383.8 ms / 261 MiB/s |
| `rust-incremental` | 109.6 µs / 8.9 MiB/s | 294.4 µs / 332 MiB/s | 2.39 ms / 418 MiB/s | 24.61 ms / 406 MiB/s | 275.4 ms / 363 MiB/s |
| `kotlin-file` | 108.8 µs / 9.0 MiB/s | 323.5 µs / 302 MiB/s | 2.51 ms / 398 MiB/s | 25.79 ms / 388 MiB/s | 274.6 ms / 364 MiB/s |
| `rust-file` | 131.7 µs / 7.4 MiB/s | 348.6 µs / 280 MiB/s | 2.57 ms / 389 MiB/s | 22.44 ms / 446 MiB/s | 260.2 ms / 384 MiB/s |

Pico de RSS por processo do harness:

| Modo | `max_rss_kb` | Aproximado |
|---|---:|---:|
| `kotlin-memory` | 193.364 kB | 189 MiB |
| `rust-direct` | 1.447.856 kB | 1,38 GiB |
| `rust-incremental` | 763.536 kB | 746 MiB |
| `kotlin-file` | 188.212 kB | 184 MiB |
| `rust-file` | 111.504 kB | 109 MiB |

## Observações

- O bridge JNA/UniFFI tem custo de chamada perceptível em entradas pequenas:
  `rust-direct` e `rust-incremental` ficam atrás do `MessageDigest` em 1 KiB e
  100 KiB neste harness. Para entradas pequenas a API Kotlin atual continua
  sendo usada no SDK.
- Nos tamanhos maiores o Rust fica próximo do `MessageDigest`; em `rust-file`
  o ganho aparece a partir de 10 MiB neste ambiente. Não há ganho declarado sem
  medição e o resultado não deve ser extrapolado para outras máquinas.
- O pico de RSS de `rust-direct` inclui o `ByteBuffer` direto alocado para a
  entrada inteira em cada chamada one-shot (`sha256Hex(ByteArray)`), enquanto o
  caminho de produção (`FileBlobStore`) usa o hasher incremental com blocos de
  até 64 KiB e um único buffer direto reutilizado.
- `sha256_file` em Rust lê o arquivo em blocos de 64 KiB, sem carregar o
  arquivo completo na memória.

## Manifesto de blocos (Fase 2)

- Comando: `cd atena-core && cargo bench -p atena-transfer --bench blocks`.
- Entrada: arquivo temporário de 64 MiB, gerado com padrão determinístico.
- Operação medida: `build_block_manifest`, uma passagem streaming com buffer
  fixo de 64 KiB calculando hash do arquivo e de cada bloco, mais validação e
  montagem do manifesto.
- Candidatos avaliados: 256 KiB, 512 KiB, 1 MiB, 2 MiB, 4 MiB e 8 MiB.

| Tamanho do bloco | Tempo médio | Throughput aproximado | Blocos por 64 MiB |
|---:|---:|---:|---:|
| 256 KiB | 310.63 ms | 206.03 MiB/s | 256 |
| 512 KiB | 318.11 ms | 201.19 MiB/s | 128 |
| 1 MiB | 302.27 ms | 211.73 MiB/s | 64 |
| 2 MiB | 308.44 ms | 207.50 MiB/s | 32 |
| 4 MiB | 317.31 ms | 201.70 MiB/s | 16 |
| 8 MiB | 314.91 ms | 203.23 MiB/s | 8 |

- A diferença entre os tamanhos ficou dentro do ruído da medição (cerca de 5%):
  o custo é dominado pelo SHA-256 em passagem única, não pela divisão em
  blocos.
- Padrão escolhido: **1 MiB** (`DEFAULT_BLOCK_SIZE_BYTES`). Para 64 MiB são 64
  descritores (JSON compacto e previsível), com granularidade de retry e
  retomada de 1 MiB; o tamanho fica gravado em cada manifesto
  (`blockSize`), então mudanças futuras não alteram arquivos já distribuídos.
- O manifesto v1 (`atena-block-manifest-v1`) e seus vetores compartilhados
  ficam em `tests/vectors/block-manifest-v1.json`.
