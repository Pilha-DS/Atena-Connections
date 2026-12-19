# Relatório de benchmarks — Atena Core (Rust) vs Kotlin

- Data: 2026-12-17 (UTC)
- Linux 7.3.6-arch1-2, Intel i9-13900H, 31 GiB; Android emulator `emulator-5554` (x86_64)
- 10 execuções medidas por cenário/implementação + aquecimento descartado; ordem alternada quando aplicável; arquivos 1 KiB–1 GiB.
- Fontes brutas: `linux-jvm.csv`, `android-jvm.csv`, `linux-net.csv`, `linux-multisource.csv`; agregação em `summary.json`.


## Tabela de entrega — JVM/FFI (médias em ms, CPU em ms, RAM em KB)

| Plataforma | Componente | Alternativa | Tam. | Média antes | Média depois | Ganho | CPU antes→depois | RAM antes→depois | FFI antes→depois | Decisão |
|---|---|---|---|---:|---:|---:|---:|---:|---:|---|
| Linux | `aes_open` | Rust | 1 KiB | 0.24 ± 0.12 | 0.01 ± 0.00 | 95.6% | 0.2→0.0 | 117276→117274 | 0→1 | Migrado para Rust |
| Linux | `aes_open` | Rust | 100 KiB | 3.14 ± 0.17 | 0.16 ± 0.02 | 95.0% | 3.1→0.2 | 156876→156846 | 0→1 | Migrado para Rust |
| Linux | `aes_open` | Rust | 1 MiB | 29.96 ± 5.59 | 2.28 ± 0.45 | 92.4% | 29.7→2.3 | 308893→308204 | 0→1 | Migrado para Rust |
| Linux | `aes_open` | Rust | 10 MiB | 285.89 ± 59.49 | 21.33 ± 4.00 | 92.5% | 283.2→20.7 | 496124→496123 | 0→1 | Migrado para Rust |
| Linux | `aes_open` | Rust | 100 MiB | 2765.81 ± 145.83 | 345.22 ± 82.67 | 87.5% | 2741.5→340.3 | 1412154→1614984 | 0→1 | Migrado para Rust |
| Linux | `aes_seal` | Rust | 1 KiB | 0.48 ± 0.48 | 0.01 ± 0.00 | 97.6% | 0.5→0.0 | 117207→117206 | 0→1 | Migrado para Rust |
| Linux | `aes_seal` | Rust | 100 KiB | 4.35 ± 1.67 | 0.19 ± 0.04 | 95.7% | 4.3→0.2 | 156580→156581 | 0→1 | Migrado para Rust |
| Linux | `aes_seal` | Rust | 1 MiB | 44.71 ± 2.50 | 3.53 ± 0.84 | 92.1% | 44.2→3.5 | 253041→252090 | 0→1 | Migrado para Rust |
| Linux | `aes_seal` | Rust | 10 MiB | 321.20 ± 60.23 | 24.12 ± 5.62 | 92.5% | 317.3→23.3 | 493373→494196 | 0→1 | Migrado para Rust |
| Linux | `aes_seal` | Rust | 100 MiB | 2849.22 ± 171.47 | 430.26 ± 144.72 | 84.9% | 2802.8→420.1 | 1286124→1488685 | 0→1 | Migrado para Rust |
| Linux | `argon2id` | Rust | — | 448.10 ± 55.05 | 375.76 ± 70.83 | 16.1% | 442.8→371.2 | 665145→694300 | 0→1 | Migrado para Rust |
| Linux | `blob_store_direct` | Rust | 1 KiB | 0.40 ± 0.09 | 0.33 ± 0.07 | 16.2% | 0.4→0.3 | 110344→110345 | 0→3 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `blob_store_direct` | Rust | 100 KiB | 0.72 ± 0.07 | 0.72 ± 0.05 | 0.9% | 0.7→0.7 | 150622→150619 | 0→3 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `blob_store_direct` | Rust | 1 MiB | 3.80 ± 0.72 | 4.04 ± 0.57 | -6.3% | 3.7→4.0 | 190463→190794 | 0→6 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `blob_store_direct` | Rust | 10 MiB | 26.56 ± 2.42 | 26.75 ± 3.17 | -0.7% | 26.3→26.5 | 354643→354639 | 0→42 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `blob_store_direct` | Rust | 100 MiB | 339.00 ± 55.46 | 343.82 ± 60.60 | -1.4% | 335.4→339.8 | 489230→489230 | 0→402 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `blob_store_direct` | Rust | 1 GiB | 3238.45 ± 153.51 | 3215.55 ± 103.37 | 0.7% | 3206.2→3175.6 | 1412246→1412246 | 0→4098 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `blob_store_stream` | Rust | 1 KiB | 0.88 ± 0.57 | 0.71 ± 0.14 | 20.2% | 0.7→0.7 | 108702→108828 | 0→3 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `blob_store_stream` | Rust | 100 KiB | 0.60 ± 0.06 | 0.73 ± 0.10 | -22.2% | 0.6→0.7 | 147828→147889 | 0→3 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `blob_store_stream` | Rust | 1 MiB | 3.30 ± 0.33 | 3.06 ± 0.38 | 7.2% | 3.3→3.0 | 181996→182047 | 0→6 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `blob_store_stream` | Rust | 10 MiB | 28.58 ± 2.55 | 25.58 ± 2.24 | 10.5% | 28.3→25.3 | 352618→352561 | 0→42 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `blob_store_stream` | Rust | 100 MiB | 322.84 ± 45.49 | 305.97 ± 49.09 | 5.2% | 319.5→302.4 | 487826→487876 | 0→402 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `blob_store_stream` | Rust | 1 GiB | 3239.83 ± 132.93 | 2997.03 ± 114.49 | 7.5% | 3208.9→2967.2 | 1412244→1412244 | 0→4098 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `copy_hash_write` | Rust | 1 KiB | 0.39 ± 0.10 | 0.17 ± 0.07 | 57.1% | 0.4→0.2 | 104577→104580 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `copy_hash_write` | Rust | 100 KiB | 0.66 ± 0.11 | 0.41 ± 0.04 | 37.6% | 0.7→0.4 | 148390→148322 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `copy_hash_write` | Rust | 1 MiB | 3.44 ± 0.68 | 2.85 ± 0.46 | 17.3% | 3.4→2.8 | 171194→171130 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `copy_hash_write` | Rust | 10 MiB | 39.24 ± 2.71 | 37.69 ± 0.35 | 3.9% | 38.8→37.3 | 356288→356288 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `copy_hash_write` | Rust | 100 MiB | 332.43 ± 60.78 | 326.14 ± 47.06 | 1.9% | 328.9→322.5 | 483176→483176 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `copy_hash_write` | Rust | 1 GiB | 3209.14 ± 113.94 | 3025.42 ± 120.99 | 5.7% | 3178.1→2989.3 | 1412248→1412245 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `ed25519_sign` | Rust | 1 KiB | 0.80 ± 0.39 | 0.11 ± 0.01 | 86.3% | 0.8→0.1 | 119535→119529 | 0→1 | Migrado para Rust |
| Linux | `ed25519_sign` | Rust | 100 KiB | 6.41 ± 2.00 | 1.18 ± 0.21 | 81.6% | 6.3→1.2 | 157351→157351 | 0→1 | Migrado para Rust |
| Linux | `ed25519_sign` | Rust | 1 MiB | 20.74 ± 1.77 | 8.61 ± 0.87 | 58.5% | 20.6→8.6 | 339791→339275 | 0→1 | Migrado para Rust |
| Linux | `ed25519_sign` | Rust | 10 MiB | 305.29 ± 42.94 | 130.51 ± 26.63 | 57.2% | 300.7→129.1 | 496161→496161 | 0→1 | Migrado para Rust |
| Linux | `ed25519_verify` | Rust | 1 KiB | 0.72 ± 0.14 | 0.17 ± 0.02 | 76.8% | 0.7→0.2 | 121097→121094 | 0→1 | Migrado para Rust |
| Linux | `ed25519_verify` | Rust | 100 KiB | 1.67 ± 0.12 | 0.67 ± 0.08 | 59.9% | 1.6→0.7 | 157420→157420 | 0→1 | Migrado para Rust |
| Linux | `ed25519_verify` | Rust | 1 MiB | 11.13 ± 0.99 | 5.20 ± 0.64 | 53.3% | 11.1→5.2 | 341505→341506 | 0→1 | Migrado para Rust |
| Linux | `ed25519_verify` | Rust | 10 MiB | 148.85 ± 26.50 | 65.03 ± 12.47 | 56.3% | 147.1→64.4 | 496203→496202 | 0→1 | Migrado para Rust |
| Linux | `ffi_overhead` | Rust | — | 0.17 ± 0.16 | 0.99 ± 0.51 | -473.9% | 0.2→1.0 | 97644→97654 | 0→20000 | Manter Kotlin |
| Linux | `gzip_compress_random` | Rust | 1 KiB | 0.42 ± 0.07 | 0.20 ± 0.03 | 51.3% | 0.4→0.2 | 137930→137864 | 0→1 | Manter Kotlin (aleatório) |
| Linux | `gzip_compress_random` | Rust | 100 KiB | 5.72 ± 0.84 | 6.17 ± 0.69 | -7.8% | 5.7→6.1 | 161861→161862 | 0→1 | Manter Kotlin (aleatório) |
| Linux | `gzip_compress_random` | Rust | 1 MiB | 86.69 ± 18.37 | 102.69 ± 18.42 | -18.4% | 85.6→101.4 | 348296→348296 | 0→1 | Manter Kotlin (aleatório) |
| Linux | `gzip_compress_random` | Rust | 10 MiB | 801.76 ± 137.53 | 894.52 ± 184.73 | -11.6% | 792.6→884.4 | 477206→477206 | 0→1 | Manter Kotlin (aleatório) |
| Linux | `gzip_compress_random` | Rust | 100 MiB | 7186.26 ± 327.52 | 8573.86 ± 211.92 | -19.3% | 7119.4→8500.1 | 1412174→1412174 | 0→1 | Manter Kotlin (aleatório) |
| Linux | `gzip_compress_text` | Rust | 1 KiB | 0.32 ± 0.04 | 0.16 ± 0.03 | 49.1% | 0.3→0.2 | 129712→129647 | 0→1 | Rust no core; compressão não usada em produção |
| Linux | `gzip_compress_text` | Rust | 100 KiB | 1.10 ± 0.17 | 0.75 ± 0.09 | 31.9% | 1.1→0.7 | 158429→158428 | 0→1 | Rust no core; compressão não usada em produção |
| Linux | `gzip_compress_text` | Rust | 1 MiB | 8.00 ± 0.82 | 4.48 ± 0.52 | 44.0% | 7.9→4.4 | 345838→345709 | 0→1 | Rust no core; compressão não usada em produção |
| Linux | `gzip_compress_text` | Rust | 10 MiB | 90.57 ± 8.86 | 50.95 ± 5.73 | 43.7% | 89.7→50.3 | 477183→477184 | 0→1 | Rust no core; compressão não usada em produção |
| Linux | `gzip_compress_text` | Rust | 100 MiB | 933.28 ± 149.08 | 436.66 ± 30.34 | 53.2% | 924.1→432.3 | 1412164→1412164 | 0→1 | Rust no core; compressão não usada em produção |
| Linux | `gzip_decompress_random` | Rust | 1 KiB | 0.35 ± 0.05 | 0.08 ± 0.01 | 77.5% | 0.3→0.1 | 141814→141717 | 0→1 | Rust no core; sem consumidor Kotlin atual |
| Linux | `gzip_decompress_random` | Rust | 100 KiB | 0.55 ± 0.10 | 0.17 ± 0.02 | 69.7% | 0.5→0.2 | 165401→165368 | 0→1 | Rust no core; sem consumidor Kotlin atual |
| Linux | `gzip_decompress_random` | Rust | 1 MiB | 2.67 ± 0.32 | 0.96 ± 0.14 | 64.1% | 2.6→0.9 | 348328→348328 | 0→1 | Rust no core; sem consumidor Kotlin atual |
| Linux | `gzip_decompress_random` | Rust | 10 MiB | 35.35 ± 4.76 | 14.51 ± 1.63 | 59.0% | 34.9→14.3 | 482098→481981 | 0→1 | Rust no core; sem consumidor Kotlin atual |
| Linux | `gzip_decompress_random` | Rust | 100 MiB | 292.19 ± 49.23 | 144.43 ± 23.03 | 50.6% | 287.6→139.6 | 1412188→1412188 | 0→1 | Rust no core; sem consumidor Kotlin atual |
| Linux | `gzip_decompress_text` | Rust | 1 KiB | 0.39 ± 0.08 | 0.09 ± 0.01 | 75.4% | 0.4→0.1 | 133582→133484 | 0→1 | Rust no core; sem consumidor Kotlin atual |
| Linux | `gzip_decompress_text` | Rust | 100 KiB | 0.39 ± 0.04 | 0.27 ± 0.02 | 32.1% | 0.4→0.3 | 158439→158439 | 0→1 | Rust no core; sem consumidor Kotlin atual |
| Linux | `gzip_decompress_text` | Rust | 1 MiB | 1.74 ± 0.12 | 1.45 ± 0.14 | 16.6% | 1.7→1.4 | 347829→347829 | 0→1 | Rust no core; sem consumidor Kotlin atual |
| Linux | `gzip_decompress_text` | Rust | 10 MiB | 23.72 ± 0.75 | 20.81 ± 0.46 | 12.3% | 23.1→20.4 | 477186→477186 | 0→1 | Rust no core; sem consumidor Kotlin atual |
| Linux | `gzip_decompress_text` | Rust | 100 MiB | 171.45 ± 47.71 | 145.10 ± 44.69 | 15.4% | 169.5→143.4 | 1412166→1412166 | 0→1 | Rust no core; sem consumidor Kotlin atual |
| Linux | `hash_ffi_256k_direct` | Rust | 1 KiB | 0.12 ± 0.03 | 0.34 ± 0.06 | -173.0% | 0.1→0.3 | 115401→115530 | 0→3 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `hash_ffi_256k_direct` | Rust | 100 KiB | 0.32 ± 0.04 | 0.59 ± 0.23 | -83.0% | 0.3→0.6 | 157696→157827 | 0→3 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `hash_ffi_256k_direct` | Rust | 1 MiB | 3.44 ± 0.13 | 3.33 ± 0.07 | 3.1% | 3.4→3.3 | 212446→212542 | 0→6 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `hash_ffi_256k_direct` | Rust | 10 MiB | 20.97 ± 1.77 | 20.20 ± 1.72 | 3.7% | 20.8→20.0 | 472868→472932 | 0→42 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `hash_ffi_256k_direct` | Rust | 100 MiB | 252.27 ± 43.41 | 254.20 ± 48.55 | -0.8% | 250.3→252.1 | 599065→599065 | 0→402 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `hash_ffi_256k_direct` | Rust | 1 GiB | 2452.98 ± 118.10 | 2431.56 ± 112.96 | 0.9% | 2425.1→2400.6 | 1414930→1414930 | 0→4098 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `hash_ffi_64k_array` | Rust | 1 KiB | 0.13 ± 0.03 | 0.08 ± 0.01 | 40.4% | 0.1→0.1 | 113328→113328 | 0→3 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `hash_ffi_64k_array` | Rust | 100 KiB | 0.34 ± 0.03 | 0.31 ± 0.02 | 6.8% | 0.3→0.3 | 155881→155881 | 0→4 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `hash_ffi_64k_array` | Rust | 1 MiB | 3.49 ± 0.06 | 3.40 ± 0.06 | 2.8% | 3.4→3.4 | 208134→208134 | 0→18 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `hash_ffi_64k_array` | Rust | 10 MiB | 26.70 ± 3.72 | 27.94 ± 3.86 | -4.6% | 26.4→27.7 | 471012→471012 | 0→162 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `hash_ffi_64k_array` | Rust | 100 MiB | 243.30 ± 51.64 | 250.32 ± 47.72 | -2.9% | 241.4→248.3 | 599064→599064 | 0→1602 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `hash_ffi_64k_array` | Rust | 1 GiB | 2482.51 ± 133.35 | 2686.75 ± 270.11 | -8.2% | 2460.2→2653.8 | 1412268→1412268 | 0→16386 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `hpke_seal` | Rust | 1 KiB | 1.42 ± 0.19 | 0.27 ± 0.02 | 81.1% | 1.4→0.3 | 124866→124851 | 0→1 | Migrado para Rust |
| Linux | `hpke_seal` | Rust | 100 KiB | 4.71 ± 0.40 | 0.48 ± 0.06 | 89.9% | 4.6→0.5 | 157750→157748 | 0→1 | Migrado para Rust |
| Linux | `hpke_seal` | Rust | 1 MiB | 25.26 ± 1.95 | 2.12 ± 0.29 | 91.6% | 25.1→2.1 | 342972→342930 | 0→1 | Migrado para Rust |
| Linux | `hpke_seal` | Rust | 10 MiB | 358.02 ± 69.80 | 60.13 ± 8.78 | 83.2% | 353.5→59.0 | 476164→504996 | 0→1 | Migrado para Rust |
| Linux | `manifest_build` | Rust | 1 KiB | 0.32 ± 0.08 | 0.07 ± 0.02 | 76.9% | 0.3→0.1 | 104804→104804 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `manifest_build` | Rust | 100 KiB | 0.58 ± 0.03 | 0.43 ± 0.02 | 24.7% | 0.6→0.4 | 153539→153505 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `manifest_build` | Rust | 1 MiB | 3.99 ± 0.36 | 3.48 ± 0.23 | 12.8% | 4.0→3.5 | 175894→175861 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `manifest_build` | Rust | 10 MiB | 37.23 ± 2.82 | 35.52 ± 3.35 | 4.6% | 36.9→35.3 | 350747→350746 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `manifest_build` | Rust | 100 MiB | 448.15 ± 97.09 | 424.13 ± 76.76 | 5.4% | 444.1→420.8 | 483224→483221 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `manifest_build` | Rust | 1 GiB | 4494.20 ± 82.73 | 4527.84 ± 130.46 | -0.7% | 4451.6→4478.0 | 1412268→1412268 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `manifest_verify` | Rust | 1 KiB | 0.34 ± 0.09 | 0.11 ± 0.06 | 69.1% | 0.3→0.1 | 104863→104865 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `manifest_verify` | Rust | 100 KiB | 0.59 ± 0.07 | 0.47 ± 0.03 | 20.8% | 0.6→0.5 | 146651→146652 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `manifest_verify` | Rust | 1 MiB | 3.84 ± 0.44 | 3.63 ± 0.35 | 5.5% | 3.8→3.6 | 178105→178071 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `manifest_verify` | Rust | 10 MiB | 58.68 ± 3.85 | 58.35 ± 0.15 | 0.6% | 58.1→57.8 | 350755→350755 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `manifest_verify` | Rust | 100 MiB | 448.50 ± 84.94 | 443.15 ± 89.61 | 1.2% | 444.5→439.0 | 486104→486104 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `manifest_verify` | Rust | 1 GiB | 4523.53 ± 248.95 | 4561.73 ± 220.56 | -0.8% | 4480.8→4511.1 | 1412268→1412268 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `sha256` | Rust | 1 KiB | 0.30 ± 0.09 | 0.08 ± 0.04 | 73.5% | 0.3→0.1 | 104116→104142 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `sha256` | Rust | 100 KiB | 0.42 ± 0.16 | 0.23 ± 0.02 | 46.0% | 0.4→0.2 | 145430→145390 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `sha256` | Rust | 1 MiB | 2.74 ± 0.28 | 2.43 ± 0.19 | 11.4% | 2.7→2.4 | 168340→168308 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `sha256` | Rust | 10 MiB | 23.95 ± 4.35 | 23.55 ± 4.79 | 1.7% | 23.8→23.4 | 356153→356054 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `sha256` | Rust | 100 MiB | 259.60 ± 54.78 | 242.52 ± 45.35 | 6.6% | 255.3→238.9 | 483169→483169 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `sha256` | Rust | 1 GiB | 2460.86 ± 165.00 | 2499.73 ± 183.91 | -1.6% | 2440.2→2473.5 | 1412188→1412188 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `upload_memory` | Rust | 1 KiB | 0.36 ± 0.09 | 0.55 ± 0.08 | -52.2% | 0.4→0.5 | 111914→112043 | 0→3 | Rust (streaming) exposto; Kotlin mantido no SDK |
| Linux | `upload_memory` | Rust | 100 KiB | 0.66 ± 0.09 | 0.80 ± 0.08 | -22.4% | 0.7→0.8 | 153739→153947 | 0→3 | Rust (streaming) exposto; Kotlin mantido no SDK |
| Linux | `upload_memory` | Rust | 1 MiB | 6.20 ± 0.46 | 4.36 ± 0.12 | 29.7% | 6.1→4.3 | 202286→201920 | 0→6 | Rust (streaming) exposto; Kotlin mantido no SDK |
| Linux | `upload_memory` | Rust | 10 MiB | 52.82 ± 6.88 | 36.30 ± 3.93 | 31.3% | 52.0→35.8 | 433424→428523 | 0→42 | Rust (streaming) exposto; Kotlin mantido no SDK |
| Linux | `upload_memory` | Rust | 100 MiB | 374.11 ± 65.25 | 284.66 ± 42.36 | 23.9% | 368.4→281.7 | 599036→599034 | 0→402 | Rust (streaming) exposto; Kotlin mantido no SDK |
| Linux | `verify` | Rust | 1 KiB | 0.24 ± 0.03 | 0.06 ± 0.02 | 73.6% | 0.2→0.1 | 104668→104666 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `verify` | Rust | 100 KiB | 0.32 ± 0.04 | 0.23 ± 0.01 | 27.2% | 0.3→0.2 | 152290→152111 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `verify` | Rust | 1 MiB | 2.19 ± 0.28 | 1.91 ± 0.24 | 12.8% | 2.2→1.9 | 173685→173652 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `verify` | Rust | 10 MiB | 20.85 ± 1.83 | 20.18 ± 2.30 | 3.2% | 20.6→20.0 | 351295→350740 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `verify` | Rust | 100 MiB | 250.40 ± 48.97 | 252.83 ± 54.58 | -1.0% | 248.1→250.6 | 483192→483191 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Linux | `verify` | Rust | 1 GiB | 2461.13 ± 111.54 | 2447.77 ± 178.32 | 0.5% | 2435.0→2422.8 | 1412264→1412264 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `aes_open` | Rust | 1 KiB | 2.52 ± 1.93 | 0.04 ± 0.01 | 98.4% | 1.0→0.0 | 125181→125133 | 0→1 | Migrado para Rust |
| Android | `aes_open` | Rust | 100 KiB | 9.12 ± 1.54 | 0.81 ± 0.06 | 91.1% | 10.0→1.0 | 126574→126557 | 0→1 | Migrado para Rust |
| Android | `aes_open` | Rust | 1 MiB | 58.12 ± 9.09 | 7.40 ± 1.70 | 87.3% | 61.0→10.0 | 139522→135018 | 0→1 | Migrado para Rust |
| Android | `aes_open` | Rust | 10 MiB | 454.21 ± 51.98 | 66.99 ± 5.28 | 85.3% | 459.0→65.0 | 226381→231252 | 0→1 | Migrado para Rust |
| Android | `aes_seal` | Rust | 1 KiB | 3.38 ± 2.45 | 0.04 ± 0.01 | 98.9% | 2.0→1.0 | 123466→123351 | 0→1 | Migrado para Rust |
| Android | `aes_seal` | Rust | 100 KiB | 17.58 ± 7.12 | 1.27 ± 0.31 | 92.8% | 16.0→4.0 | 128371→128972 | 0→1 | Migrado para Rust |
| Android | `aes_seal` | Rust | 1 MiB | 82.85 ± 4.77 | 10.10 ± 1.50 | 87.8% | 83.0→11.0 | 139445→140018 | 0→1 | Migrado para Rust |
| Android | `aes_seal` | Rust | 10 MiB | 469.80 ± 57.89 | 69.11 ± 11.27 | 85.3% | 480.0→67.0 | 226452→232384 | 0→1 | Migrado para Rust |
| Android | `argon2id` | Rust | — | 2353.20 ± 1569.63 | 1020.09 ± 553.39 | 56.7% | 1764.0→733.0 | 289551→314225 | 0→1 | Migrado para Rust |
| Android | `blob_store_direct` | Rust | 1 KiB | 5.80 ± 3.64 | 10.36 ± 8.84 | -78.6% | 2.0→2.0 | 120723→120464 | 0→3 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `blob_store_direct` | Rust | 100 KiB | 6.42 ± 2.39 | 9.10 ± 2.23 | -41.7% | 4.0→7.0 | 121626→121991 | 0→3 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `blob_store_direct` | Rust | 1 MiB | 25.02 ± 3.24 | 29.81 ± 1.87 | -19.1% | 24.0→35.0 | 123480→123865 | 0→6 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `blob_store_direct` | Rust | 10 MiB | 141.32 ± 13.99 | 177.86 ± 24.48 | -25.9% | 140.0→174.0 | 125124→125493 | 0→42 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `blob_store_direct` | Rust | 100 MiB | 1185.94 ± 139.09 | 1536.93 ± 194.49 | -29.6% | 1168.0→1521.0 | 189597→189966 | 0→402 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `blob_store_stream` | Rust | 1 KiB | 4.76 ± 3.13 | 4.33 ± 2.90 | 8.9% | 2.0→0.0 | 119831→119818 | 0→3 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `blob_store_stream` | Rust | 100 KiB | 6.04 ± 1.96 | 6.12 ± 2.24 | -1.4% | 6.0→5.0 | 125566→125669 | 0→3 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `blob_store_stream` | Rust | 1 MiB | 22.57 ± 2.46 | 24.94 ± 1.14 | -10.5% | 22.0→27.0 | 126968→127070 | 0→6 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `blob_store_stream` | Rust | 10 MiB | 162.69 ± 29.87 | 172.63 ± 16.21 | -6.1% | 160.0→169.0 | 130482→130559 | 0→42 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `blob_store_stream` | Rust | 100 MiB | 1190.68 ± 147.78 | 1331.60 ± 158.92 | -11.8% | 1172.0→1318.0 | 194919→194983 | 0→402 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `copy_hash_write` | Rust | 1 KiB | 1.15 ± 1.11 | 0.53 ± 0.08 | 54.0% | 0.0→2.0 | 119105→119092 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `copy_hash_write` | Rust | 100 KiB | 2.93 ± 0.48 | 4.20 ± 1.55 | -43.3% | 2.0→4.0 | 124125→124270 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `copy_hash_write` | Rust | 1 MiB | 14.73 ± 1.23 | 18.84 ± 3.39 | -27.9% | 14.0→20.0 | 123017→123192 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `copy_hash_write` | Rust | 10 MiB | 138.46 ± 13.52 | 165.71 ± 29.08 | -19.7% | 135.0→164.0 | 126197→126372 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `copy_hash_write` | Rust | 100 MiB | 1219.35 ± 74.29 | 1418.09 ± 100.29 | -16.3% | 1203.0→1406.0 | 171926→172088 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `ed25519_sign` | Rust | 1 KiB | 7.72 ± 1.95 | 0.37 ± 0.05 | 95.2% | 6.0→2.0 | 124488→124475 | 0→1 | Migrado para Rust |
| Android | `ed25519_sign` | Rust | 100 KiB | 12.93 ± 4.95 | 6.73 ± 4.45 | 48.0% | 3.0→5.0 | 124688→124676 | 0→1 | Migrado para Rust |
| Android | `ed25519_sign` | Rust | 1 MiB | 46.05 ± 4.18 | 30.48 ± 4.36 | 33.8% | 47.0→28.0 | 133448→132078 | 0→1 | Migrado para Rust |
| Android | `ed25519_sign` | Rust | 10 MiB | 299.34 ± 32.46 | 193.10 ± 30.15 | 35.5% | 301.0→191.0 | 193205→198296 | 0→1 | Migrado para Rust |
| Android | `ed25519_verify` | Rust | 1 KiB | 12.56 ± 5.26 | 1.02 ± 1.32 | 91.9% | 8.0→0.0 | 125862→125818 | 0→1 | Migrado para Rust |
| Android | `ed25519_verify` | Rust | 100 KiB | 10.73 ± 4.50 | 3.13 ± 1.39 | 70.9% | 6.0→4.0 | 127297→127322 | 0→1 | Migrado para Rust |
| Android | `ed25519_verify` | Rust | 1 MiB | 29.20 ± 3.23 | 17.08 ± 1.72 | 41.5% | 29.0→17.0 | 137463→137947 | 0→1 | Migrado para Rust |
| Android | `ed25519_verify` | Rust | 10 MiB | 152.71 ± 19.21 | 101.79 ± 11.65 | 33.3% | 152.0→101.0 | 182158→187252 | 0→1 | Migrado para Rust |
| Android | `ffi_overhead` | Rust | — | 0.32 ± 0.84 | 6.54 ± 3.06 | -1915.1% | 0.0→3.0 | 181275→181288 | 0→20000 | Manter Kotlin |
| Android | `gzip_compress_random` | Rust | 1 KiB | 3.44 ± 3.25 | 2.69 ± 2.07 | 22.0% | 1.0→3.0 | 120418→120418 | 0→1 | Manter Kotlin (aleatório) |
| Android | `gzip_compress_random` | Rust | 100 KiB | 15.42 ± 3.44 | 18.98 ± 4.72 | -23.1% | 13.0→17.0 | 134594→134755 | 0→1 | Manter Kotlin (aleatório) |
| Android | `gzip_compress_random` | Rust | 1 MiB | 135.80 ± 23.50 | 167.04 ± 25.41 | -23.0% | 123.0→161.0 | 137756→138185 | 0→1 | Manter Kotlin (aleatório) |
| Android | `gzip_compress_random` | Rust | 10 MiB | 870.85 ± 107.19 | 1177.99 ± 88.58 | -35.3% | 860.0→1168.0 | 166038→166448 | 0→1 | Manter Kotlin (aleatório) |
| Android | `gzip_compress_text` | Rust | 1 KiB | 4.84 ± 3.62 | 16.23 ± 22.24 | -235.3% | 6.0→10.0 | 124114→123917 | 0→1 | Rust no core; compressão não usada em produção |
| Android | `gzip_compress_text` | Rust | 100 KiB | 2.70 ± 0.35 | 2.06 ± 0.72 | 23.6% | 3.0→3.0 | 131156→131182 | 0→1 | Rust no core; compressão não usada em produção |
| Android | `gzip_compress_text` | Rust | 1 MiB | 13.97 ± 1.56 | 8.29 ± 0.61 | 40.7% | 14.0→11.0 | 141947→142224 | 0→1 | Rust no core; compressão não usada em produção |
| Android | `gzip_compress_text` | Rust | 10 MiB | 106.39 ± 6.25 | 62.88 ± 5.78 | 40.9% | 105.0→64.0 | 162554→162729 | 0→1 | Rust no core; compressão não usada em produção |
| Android | `gzip_decompress_random` | Rust | 1 KiB | 1.22 ± 0.40 | 0.75 ± 0.21 | 38.3% | 0.0→1.0 | 123067→123054 | 0→1 | Rust no core; sem consumidor Kotlin atual |
| Android | `gzip_decompress_random` | Rust | 100 KiB | 5.37 ± 3.17 | 3.75 ± 4.53 | 30.2% | 3.0→6.0 | 122864→122051 | 0→1 | Rust no core; sem consumidor Kotlin atual |
| Android | `gzip_decompress_random` | Rust | 1 MiB | 19.31 ± 2.67 | 5.65 ± 0.75 | 70.7% | 18.0→7.0 | 126239→126682 | 0→1 | Rust no core; sem consumidor Kotlin atual |
| Android | `gzip_decompress_random` | Rust | 10 MiB | 95.99 ± 16.38 | 22.50 ± 2.25 | 76.6% | 95.0→23.0 | 172960→173397 | 0→1 | Rust no core; sem consumidor Kotlin atual |
| Android | `gzip_decompress_text` | Rust | 1 KiB | 1.18 ± 0.11 | 0.87 ± 0.23 | 25.9% | 0.0→1.0 | 121672→121672 | 0→1 | Rust no core; sem consumidor Kotlin atual |
| Android | `gzip_decompress_text` | Rust | 100 KiB | 4.02 ± 4.97 | 1.79 ± 0.33 | 55.4% | 3.0→2.0 | 137600→137698 | 0→1 | Rust no core; sem consumidor Kotlin atual |
| Android | `gzip_decompress_text` | Rust | 1 MiB | 12.41 ± 6.35 | 7.78 ± 2.47 | 37.3% | 10.0→5.0 | 122958→123117 | 0→1 | Rust no core; sem consumidor Kotlin atual |
| Android | `gzip_decompress_text` | Rust | 10 MiB | 30.67 ± 1.90 | 21.23 ± 1.15 | 30.8% | 28.0→22.0 | 169444→169795 | 0→1 | Rust no core; sem consumidor Kotlin atual |
| Android | `hash_ffi_256k_direct` | Rust | 1 KiB | 0.77 ± 1.00 | 0.23 ± 0.10 | 69.7% | 2.0→0.0 | 124583→124609 | 0→3 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `hash_ffi_256k_direct` | Rust | 100 KiB | 1.63 ± 0.17 | 2.12 ± 0.53 | -29.6% | 2.0→3.0 | 134370→134396 | 0→3 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `hash_ffi_256k_direct` | Rust | 1 MiB | 15.41 ± 2.20 | 22.06 ± 6.22 | -43.1% | 15.0→21.0 | 134334→134449 | 0→6 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `hash_ffi_256k_direct` | Rust | 10 MiB | 99.67 ± 13.91 | 121.02 ± 14.76 | -21.4% | 98.0→124.0 | 132238→134097 | 0→42 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `hash_ffi_256k_direct` | Rust | 100 MiB | 823.35 ± 138.23 | 1065.47 ± 142.54 | -29.4% | 814.0→1054.0 | 184261→184389 | 0→402 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `hash_ffi_64k_array` | Rust | 1 KiB | 0.54 ± 0.73 | 0.72 ± 1.09 | -33.5% | 1.0→1.0 | 123150→123150 | 0→3 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `hash_ffi_64k_array` | Rust | 100 KiB | 1.99 ± 0.24 | 4.53 ± 5.61 | -127.1% | 4.0→1.0 | 131209→131222 | 0→4 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `hash_ffi_64k_array` | Rust | 1 MiB | 14.18 ± 1.75 | 22.00 ± 2.79 | -55.1% | 16.0→22.0 | 129892→129892 | 0→18 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `hash_ffi_64k_array` | Rust | 10 MiB | 109.45 ± 22.75 | 134.61 ± 29.82 | -23.0% | 109.0→133.0 | 133040→133040 | 0→162 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `hash_ffi_64k_array` | Rust | 100 MiB | 898.84 ± 178.32 | 1219.49 ± 267.39 | -35.7% | 895.0→1208.0 | 179832→179832 | 0→1602 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `hpke_seal` | Rust | 1 KiB | 18.96 ± 5.79 | 1.19 ± 0.67 | 93.7% | 16.0→1.0 | 127510→127447 | 0→1 | Migrado para Rust |
| Android | `hpke_seal` | Rust | 100 KiB | 32.31 ± 12.90 | 4.79 ± 5.13 | 85.2% | 16.0→1.0 | 134518→134537 | 0→1 | Migrado para Rust |
| Android | `hpke_seal` | Rust | 1 MiB | 83.91 ± 7.10 | 13.60 ± 9.33 | 83.8% | 85.0→12.0 | 139078→139698 | 0→1 | Migrado para Rust |
| Android | `hpke_seal` | Rust | 10 MiB | 425.71 ± 48.80 | 80.63 ± 10.66 | 81.1% | 441.0→82.0 | 215889→214835 | 0→1 | Migrado para Rust |
| Android | `manifest_build` | Rust | 1 KiB | 0.53 ± 0.17 | 0.59 ± 1.07 | -9.7% | 1.0→1.0 | 120500→120500 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `manifest_build` | Rust | 100 KiB | 4.63 ± 1.03 | 7.20 ± 3.05 | -55.6% | 6.0→5.0 | 126345→126332 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `manifest_build` | Rust | 1 MiB | 36.00 ± 24.82 | 56.10 ± 32.01 | -55.8% | 29.0→40.0 | 125105→125092 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `manifest_build` | Rust | 10 MiB | 208.76 ± 29.75 | 260.17 ± 26.44 | -24.6% | 205.0→259.0 | 128240→128240 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `manifest_build` | Rust | 100 MiB | 1964.86 ± 161.02 | 2601.59 ± 229.94 | -32.4% | 1949.0→2579.0 | 174443→174392 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `manifest_verify` | Rust | 1 KiB | 1.43 ± 2.25 | 0.51 ± 0.67 | 64.5% | 1.0→0.0 | 121818→121806 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `manifest_verify` | Rust | 100 KiB | 3.77 ± 0.32 | 3.82 ± 0.31 | -1.2% | 7.0→3.0 | 128572→128546 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `manifest_verify` | Rust | 1 MiB | 54.57 ± 21.98 | 65.97 ± 17.66 | -20.9% | 33.0→37.0 | 127230→127153 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `manifest_verify` | Rust | 10 MiB | 222.73 ± 37.96 | 290.70 ± 57.20 | -30.5% | 220.0→286.0 | 130416→130416 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `manifest_verify` | Rust | 100 MiB | 1905.10 ± 217.61 | 2562.97 ± 507.54 | -34.5% | 1887.0→2534.0 | 177003→176939 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `sha256` | Rust | 1 KiB | 1.06 ± 1.13 | 0.37 ± 0.67 | 64.7% | 0.0→0.0 | 116543→116417 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `sha256` | Rust | 100 KiB | 4.15 ± 2.11 | 6.58 ± 6.44 | -58.5% | 2.0→4.0 | 123160→123766 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `sha256` | Rust | 1 MiB | 34.00 ± 24.52 | 39.91 ± 16.99 | -17.4% | 24.0→26.0 | 137018→135121 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `sha256` | Rust | 10 MiB | 126.56 ± 14.02 | 163.66 ± 13.29 | -29.3% | 127.0→162.0 | 122045→122006 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `sha256` | Rust | 100 MiB | 1039.22 ± 104.19 | 1336.53 ± 107.98 | -28.6% | 1032.0→1328.0 | 167605→167579 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `upload_memory` | Rust | 1 KiB | 3.81 ± 1.85 | 2.98 ± 1.39 | 21.9% | 5.0→2.0 | 121150→121150 | 0→3 | Rust (streaming) exposto; Kotlin mantido no SDK |
| Android | `upload_memory` | Rust | 100 KiB | 5.30 ± 1.89 | 6.60 ± 1.98 | -24.6% | 3.0→6.0 | 129611→129675 | 0→3 | Rust (streaming) exposto; Kotlin mantido no SDK |
| Android | `upload_memory` | Rust | 1 MiB | 23.21 ± 3.94 | 23.14 ± 3.36 | 0.3% | 26.0→23.0 | 132578→132155 | 0→6 | Rust (streaming) exposto; Kotlin mantido no SDK |
| Android | `upload_memory` | Rust | 10 MiB | 170.32 ± 26.23 | 170.91 ± 21.84 | -0.3% | 168.0→165.0 | 166362→152862 | 0→42 | Rust (streaming) exposto; Kotlin mantido no SDK |
| Android | `verify` | Rust | 1 KiB | 0.99 ± 1.11 | 0.22 ± 0.12 | 77.9% | 0.0→0.0 | 117799→117799 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `verify` | Rust | 100 KiB | 5.73 ± 3.41 | 4.91 ± 2.23 | 14.4% | 3.0→2.0 | 121646→121621 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `verify` | Rust | 1 MiB | 21.31 ± 9.70 | 26.02 ± 7.24 | -22.1% | 17.0→24.0 | 120822→120809 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `verify` | Rust | 10 MiB | 113.75 ± 19.33 | 137.15 ± 12.69 | -20.6% | 114.0→136.0 | 124080→124029 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |
| Android | `verify` | Rust | 100 MiB | 1145.43 ± 47.41 | 1362.99 ± 115.22 | -19.0% | 1136.0→1348.0 | 169666→169602 | 0→1 | Manter Kotlin (ganho inconsistente / negativo) |

## Resultados individuais das 10 execuções (JVM/FFI, ms)


### LINUX

| Cenário | Tam. | Antes (10x) | Depois (10x) |
|---|---|---|---|
| `aes_open` | 1 KiB | 0.272, 0.542, 0.236, 0.299, 0.179, 0.163, 0.156, 0.168, 0.187, 0.228 | 0.014, 0.009, 0.019, 0.009, 0.010, 0.008, 0.010, 0.012, 0.010, 0.006 |
| `aes_open` | 100 KiB | 3.203, 3.508, 3.214, 3.016, 3.096, 3.102, 3.031, 2.927, 3.047, 3.292 | 0.155, 0.139, 0.158, 0.141, 0.200, 0.146, 0.178, 0.134, 0.175, 0.154 |
| `aes_open` | 1 MiB | 38.939, 37.739, 36.723, 27.387, 27.286, 24.183, 28.707, 25.676, 25.184, 27.782 | 2.906, 3.101, 2.241, 1.600, 2.306, 2.527, 2.132, 1.962, 1.983, 2.085 |
| `aes_open` | 10 MiB | 273.992, 260.332, 239.236, 271.723, 253.553, 385.341, 382.954, 330.932, 222.216, 238.609 | 20.539, 20.408, 15.150, 21.529, 27.168, 23.170, 25.407, 25.412, 17.437, 17.030 |
| `aes_open` | 100 MiB | 2498.613, 3089.455, 2691.077, 2725.311, 2727.059, 2749.242, 2757.655, 2780.389, 2829.223, 2810.058 | 460.143, 467.068, 451.594, 352.826, 302.156, 274.033, 260.474, 287.406, 308.629, 287.834 |
| `aes_seal` | 1 KiB | 1.328, 1.218, 0.915, 0.269, 0.158, 0.149, 0.139, 0.168, 0.216, 0.190 | 0.023, 0.008, 0.015, 0.008, 0.012, 0.007, 0.009, 0.010, 0.012, 0.009 |
| `aes_seal` | 100 KiB | 6.575, 6.264, 5.959, 5.761, 4.760, 3.016, 2.831, 3.137, 2.706, 2.461 | 0.213, 0.211, 0.198, 0.161, 0.202, 0.140, 0.199, 0.238, 0.178, 0.119 |
| `aes_seal` | 1 MiB | 42.907, 45.595, 50.053, 45.534, 46.291, 44.772, 40.583, 44.560, 43.358, 43.424 | 3.610, 3.310, 5.049, 4.603, 3.117, 2.531, 3.206, 2.344, 3.813, 3.721 |
| `aes_seal` | 10 MiB | 315.833, 401.128, 397.315, 283.267, 246.753, 281.428, 248.687, 303.075, 335.331, 399.211 | 25.725, 26.497, 34.315, 29.985, 16.690, 23.686, 19.087, 16.727, 23.087, 25.365 |
| `aes_seal` | 100 MiB | 2679.308, 2564.980, 2960.043, 2600.048, 3021.319, 2904.260, 2981.762, 3017.370, 2881.073, 2882.050 | 468.569, 449.116, 667.053, 347.929, 703.421, 372.191, 318.951, 328.320, 311.926, 335.141 |
| `argon2id` | — | 379.933, 375.087, 477.722, 469.211, 410.306, 388.325, 486.924, 526.198, 463.044, 504.199 | 287.348, 267.920, 440.640, 355.144, 339.767, 372.070, 497.886, 444.007, 366.647, 386.178 |
| `blob_store_direct` | 1 KiB | 0.355, 0.386, 0.379, 0.537, 0.435, 0.558, 0.385, 0.278, 0.289, 0.374 | 0.278, 0.390, 0.335, 0.453, 0.416, 0.317, 0.288, 0.319, 0.307, 0.230 |
| `blob_store_direct` | 100 KiB | 0.761, 0.762, 0.784, 0.751, 0.720, 0.644, 0.636, 0.837, 0.633, 0.714 | 0.691, 0.805, 0.771, 0.719, 0.703, 0.682, 0.664, 0.700, 0.682, 0.759 |
| `blob_store_direct` | 1 MiB | 2.950, 3.340, 3.124, 3.189, 3.056, 4.466, 4.572, 4.500, 4.215, 4.583 | 3.830, 4.198, 3.446, 3.110, 3.438, 3.944, 4.737, 4.560, 4.609, 4.515 |
| `blob_store_direct` | 10 MiB | 28.153, 30.133, 28.923, 26.150, 25.479, 26.859, 22.388, 27.007, 23.079, 27.383 | 30.766, 32.041, 27.725, 22.707, 27.605, 23.140, 27.524, 22.972, 26.432, 26.601 |
| `blob_store_direct` | 100 MiB | 285.395, 358.723, 405.681, 270.496, 280.611, 283.150, 399.850, 344.381, 408.413, 353.293 | 291.227, 288.558, 409.132, 315.238, 278.074, 273.493, 407.104, 400.258, 418.120, 357.032 |
| `blob_store_direct` | 1 GiB | 3268.979, 3128.789, 3219.933, 3289.868, 3105.262, 3198.312, 3625.909, 3286.072, 3106.433, 3154.989 | 3325.353, 3247.977, 3230.101, 3361.808, 3077.729, 3048.576, 3237.052, 3295.823, 3129.026, 3202.064 |
| `blob_store_stream` | 1 KiB | 0.499, 2.355, 0.423, 0.599, 0.768, 1.113, 0.686, 1.012, 0.912, 0.475 | 0.824, 0.798, 0.494, 0.524, 0.689, 0.909, 0.848, 0.736, 0.664, 0.570 |
| `blob_store_stream` | 100 KiB | 0.526, 0.600, 0.575, 0.614, 0.490, 0.693, 0.653, 0.576, 0.631, 0.630 | 0.587, 0.621, 0.671, 0.745, 0.836, 0.743, 0.736, 0.729, 0.936, 0.714 |
| `blob_store_stream` | 1 MiB | 3.575, 3.225, 3.172, 2.919, 2.888, 3.001, 3.795, 3.711, 3.521, 3.217 | 3.149, 3.336, 2.959, 2.752, 2.629, 2.677, 3.881, 3.295, 2.960, 2.994 |
| `blob_store_stream` | 10 MiB | 24.393, 29.157, 28.884, 29.586, 28.187, 26.551, 31.797, 27.916, 26.353, 33.005 | 24.352, 24.166, 28.959, 21.657, 23.584, 25.174, 25.892, 28.006, 27.630, 26.365 |
| `blob_store_stream` | 100 MiB | 341.630, 329.241, 275.733, 311.915, 294.373, 400.345, 330.802, 272.633, 280.418, 391.313 | 374.900, 373.261, 274.835, 300.023, 288.573, 375.984, 270.956, 282.781, 264.604, 253.780 |
| `blob_store_stream` | 1 GiB | 2991.033, 3166.023, 3389.615, 3252.876, 3429.036, 3209.030, 3217.888, 3230.840, 3130.994, 3380.956 | 3129.062, 3032.963, 2921.569, 2949.302, 3007.779, 2969.436, 2762.116, 3053.810, 3173.915, 2970.375 |
| `copy_hash_write` | 1 KiB | 0.336, 0.407, 0.252, 0.624, 0.450, 0.365, 0.408, 0.324, 0.381, 0.375 | 0.136, 0.099, 0.137, 0.204, 0.337, 0.170, 0.160, 0.106, 0.202, 0.134 |
| `copy_hash_write` | 100 KiB | 0.574, 0.767, 0.641, 0.643, 0.662, 0.590, 0.558, 0.922, 0.634, 0.646 | 0.408, 0.408, 0.450, 0.412, 0.465, 0.369, 0.354, 0.396, 0.471, 0.407 |
| `copy_hash_write` | 1 MiB | 4.200, 3.793, 3.330, 2.969, 2.748, 2.771, 2.745, 4.617, 4.046, 3.191 | 3.700, 3.253, 2.876, 2.530, 2.407, 2.381, 2.335, 2.846, 3.351, 2.769 |
| `copy_hash_write` | 10 MiB | 39.969, 40.138, 40.059, 40.195, 39.901, 40.208, 40.233, 40.129, 40.008, 31.519 | 37.525, 37.243, 37.927, 37.708, 38.278, 37.717, 37.898, 37.663, 37.880, 37.074 |
| `copy_hash_write` | 100 MiB | 408.843, 261.555, 297.120, 399.733, 399.709, 298.418, 290.978, 287.838, 399.631, 280.426 | 373.356, 256.290, 365.663, 380.205, 311.367, 306.351, 302.473, 258.718, 377.230, 329.760 |
| `copy_hash_write` | 1 GiB | 3089.701, 3175.902, 3203.715, 3512.223, 3202.877, 3136.578, 3228.120, 3208.725, 3154.044, 3179.499 | 3053.313, 2973.446, 2988.585, 2994.438, 3082.269, 3039.115, 2949.777, 2982.161, 3324.770, 2866.277 |
| `ed25519_sign` | 1 KiB | 1.160, 1.405, 1.480, 0.643, 0.609, 0.558, 0.535, 0.496, 0.496, 0.650 | 0.122, 0.104, 0.112, 0.097, 0.102, 0.128, 0.114, 0.099, 0.118, 0.106 |
| `ed25519_sign` | 100 KiB | 11.465, 6.803, 7.538, 6.274, 5.083, 5.032, 5.506, 4.898, 4.902, 6.648 | 1.651, 1.249, 1.200, 1.241, 1.005, 0.962, 0.972, 0.997, 1.196, 1.299 |
| `ed25519_sign` | 1 MiB | 18.790, 20.473, 21.523, 18.371, 23.397, 21.538, 21.005, 21.271, 18.286, 22.784 | 10.061, 8.958, 9.007, 8.502, 9.219, 8.367, 7.877, 7.348, 7.453, 9.304 |
| `ed25519_sign` | 10 MiB | 312.666, 340.146, 340.192, 325.746, 272.393, 234.140, 236.126, 306.732, 343.652, 341.122 | 150.402, 149.849, 150.074, 151.189, 107.199, 110.193, 91.542, 92.206, 151.645, 150.836 |
| `ed25519_verify` | 1 KiB | 1.012, 0.693, 0.787, 0.880, 0.698, 0.692, 0.685, 0.571, 0.572, 0.609 | 0.161, 0.142, 0.162, 0.149, 0.194, 0.162, 0.183, 0.150, 0.200, 0.164 |
| `ed25519_verify` | 100 KiB | 1.739, 1.670, 1.640, 1.594, 1.578, 1.633, 1.615, 1.620, 1.650, 1.979 | 0.677, 0.598, 0.641, 0.608, 0.859, 0.753, 0.638, 0.592, 0.685, 0.651 |
| `ed25519_verify` | 1 MiB | 11.404, 10.118, 9.539, 11.140, 10.842, 10.764, 13.157, 10.817, 11.701, 11.784 | 4.706, 4.379, 4.795, 5.552, 5.177, 4.836, 5.485, 4.828, 6.570, 5.665 |
| `ed25519_verify` | 10 MiB | 139.651, 139.505, 135.737, 102.591, 162.564, 172.995, 173.952, 173.953, 173.380, 114.162 | 61.771, 59.866, 51.000, 46.225, 77.196, 76.971, 76.482, 76.564, 73.068, 51.161 |
| `ffi_overhead` | — | 0.374, 0.520, 0.202, 0.178, 0.135, 0.126, 0.124, 0.026, 0.023, 0.023 | 2.036, 1.880, 0.846, 0.763, 0.826, 0.783, 0.713, 0.693, 0.708, 0.690 |
| `gzip_compress_random` | 1 KiB | 0.474, 0.355, 0.301, 0.399, 0.381, 0.552, 0.480, 0.434, 0.408, 0.383 | 0.176, 0.175, 0.212, 0.177, 0.249, 0.211, 0.243, 0.168, 0.229, 0.189 |
| `gzip_compress_random` | 100 KiB | 6.978, 5.165, 4.931, 4.593, 6.160, 5.907, 5.373, 5.583, 7.152, 5.403 | 5.898, 5.874, 5.702, 5.396, 7.709, 6.809, 6.135, 5.659, 6.570, 5.939 |
| `gzip_compress_random` | 1 MiB | 101.640, 104.910, 120.903, 88.834, 80.885, 78.869, 83.218, 79.682, 71.775, 56.210 | 122.710, 117.270, 121.157, 112.050, 101.156, 98.470, 109.311, 101.566, 74.130, 69.043 |
| `gzip_compress_random` | 10 MiB | 977.792, 796.335, 938.147, 790.833, 815.194, 983.214, 814.429, 606.850, 675.369, 619.388 | 717.212, 764.583, 734.276, 708.726, 742.184, 1083.283, 950.348, 1195.025, 945.995, 1103.583 |
| `gzip_compress_random` | 100 MiB | 7139.745, 7638.390, 6860.192, 6639.569, 7546.689, 7080.272, 6860.448, 7380.092, 7427.114, 7290.058 | 8504.511, 8449.372, 8606.976, 8515.003, 8939.035, 8460.067, 8895.844, 8479.819, 8652.319, 8235.682 |
| `gzip_compress_text` | 1 KiB | 0.345, 0.309, 0.297, 0.334, 0.359, 0.307, 0.262, 0.334, 0.292, 0.380 | 0.158, 0.167, 0.181, 0.138, 0.204, 0.162, 0.143, 0.128, 0.206, 0.152 |
| `gzip_compress_text` | 100 KiB | 1.410, 1.240, 1.101, 1.085, 1.287, 1.160, 1.032, 0.923, 0.891, 0.904 | 0.839, 0.835, 0.724, 0.731, 0.758, 0.707, 0.693, 0.688, 0.622, 0.921 |
| `gzip_compress_text` | 1 MiB | 8.224, 7.139, 7.326, 7.603, 9.899, 7.604, 7.260, 8.476, 8.143, 8.340 | 4.621, 4.169, 3.886, 4.002, 4.468, 4.108, 5.483, 4.156, 5.125, 4.754 |
| `gzip_compress_text` | 10 MiB | 91.907, 91.544, 77.289, 79.609, 79.976, 92.876, 96.798, 97.160, 94.042, 104.521 | 51.560, 49.255, 41.099, 46.125, 45.054, 51.080, 57.469, 58.476, 52.492, 56.923 |
| `gzip_compress_text` | 100 MiB | 706.940, 1182.150, 764.093, 1058.006, 957.975, 962.545, 942.721, 880.134, 1077.363, 800.860 | 425.261, 413.725, 397.965, 406.083, 488.579, 428.628, 431.996, 481.961, 455.650, 436.802 |
| `gzip_decompress_random` | 1 KiB | 0.307, 0.414, 0.357, 0.456, 0.378, 0.353, 0.304, 0.327, 0.315, 0.318 | 0.083, 0.073, 0.103, 0.072, 0.096, 0.071, 0.081, 0.062, 0.085, 0.070 |
| `gzip_decompress_random` | 100 KiB | 0.457, 0.504, 0.513, 0.523, 0.521, 0.426, 0.531, 0.727, 0.637, 0.667 | 0.147, 0.128, 0.163, 0.146, 0.156, 0.162, 0.200, 0.202, 0.189, 0.172 |
| `gzip_decompress_random` | 1 MiB | 3.136, 3.171, 3.001, 2.628, 2.535, 2.547, 2.313, 2.401, 2.330, 2.594 | 1.150, 1.171, 1.047, 0.989, 0.999, 0.936, 0.846, 0.836, 0.788, 0.796 |
| `gzip_decompress_random` | 10 MiB | 28.433, 30.371, 27.646, 37.208, 39.608, 37.373, 38.331, 36.359, 41.187, 36.954 | 13.309, 11.804, 13.487, 12.345, 15.795, 15.572, 15.120, 15.477, 16.409, 15.774 |
| `gzip_decompress_random` | 100 MiB | 267.663, 263.744, 348.928, 363.598, 301.622, 253.850, 272.368, 247.618, 238.063, 364.403 | 130.532, 127.828, 163.229, 159.561, 122.164, 120.972, 146.788, 121.627, 166.226, 185.356 |
| `gzip_decompress_text` | 1 KiB | 0.374, 0.343, 0.431, 0.329, 0.347, 0.366, 0.323, 0.332, 0.440, 0.567 | 0.094, 0.086, 0.122, 0.101, 0.090, 0.100, 0.087, 0.090, 0.094, 0.085 |
| `gzip_decompress_text` | 100 KiB | 0.413, 0.366, 0.362, 0.405, 0.345, 0.353, 0.421, 0.462, 0.375, 0.413 | 0.272, 0.240, 0.283, 0.260, 0.256, 0.225, 0.269, 0.268, 0.318, 0.266 |
| `gzip_decompress_text` | 1 MiB | 1.763, 1.751, 2.014, 1.788, 1.698, 1.733, 1.672, 1.770, 1.576, 1.647 | 1.365, 1.346, 1.834, 1.502, 1.494, 1.359, 1.379, 1.427, 1.413, 1.393 |
| `gzip_decompress_text` | 10 MiB | 25.335, 24.483, 23.904, 22.871, 23.259, 23.539, 23.928, 22.919, 23.238, 23.737 | 20.697, 20.171, 21.071, 20.444, 20.529, 20.538, 21.362, 21.659, 20.621, 21.006 |
| `gzip_decompress_text` | 100 MiB | 224.114, 242.160, 213.831, 131.304, 132.909, 127.324, 134.777, 147.151, 137.062, 223.903 | 204.490, 221.510, 114.846, 110.931, 124.468, 116.634, 110.468, 116.875, 130.273, 200.552 |
| `hash_ffi_256k_direct` | 1 KiB | 0.098, 0.100, 0.087, 0.178, 0.108, 0.150, 0.136, 0.140, 0.101, 0.148 | 0.282, 0.257, 0.281, 0.309, 0.418, 0.418, 0.396, 0.364, 0.366, 0.307 |
| `hash_ffi_256k_direct` | 100 KiB | 0.340, 0.374, 0.324, 0.307, 0.280, 0.423, 0.308, 0.288, 0.283, 0.323 | 0.555, 0.566, 1.243, 0.615, 0.503, 0.493, 0.556, 0.503, 0.470, 0.442 |
| `hash_ffi_256k_direct` | 1 MiB | 3.502, 3.452, 3.425, 3.505, 3.474, 3.534, 3.426, 3.529, 3.429, 3.101 | 3.434, 3.344, 3.343, 3.303, 3.304, 3.294, 3.314, 3.462, 3.308, 3.201 |
| `hash_ffi_256k_direct` | 10 MiB | 22.127, 19.326, 18.162, 20.663, 20.070, 20.045, 22.565, 22.898, 20.178, 23.712 | 17.905, 19.932, 21.151, 17.078, 20.027, 22.732, 20.280, 20.870, 22.125, 19.911 |
| `hash_ffi_256k_direct` | 100 MiB | 225.792, 218.637, 320.079, 246.071, 204.233, 235.927, 241.066, 215.590, 295.067, 320.210 | 241.990, 221.291, 309.565, 309.632, 207.247, 224.939, 205.656, 204.295, 309.482, 307.905 |
| `hash_ffi_256k_direct` | 1 GiB | 2583.844, 2371.251, 2356.745, 2510.622, 2497.050, 2516.739, 2486.866, 2335.159, 2619.501, 2252.056 | 2576.557, 2435.039, 2549.450, 2412.765, 2394.714, 2235.272, 2558.884, 2297.895, 2480.259, 2374.777 |
| `hash_ffi_64k_array` | 1 KiB | 0.195, 0.163, 0.130, 0.125, 0.096, 0.104, 0.108, 0.108, 0.092, 0.149 | 0.091, 0.073, 0.064, 0.078, 0.065, 0.062, 0.061, 0.089, 0.095, 0.079 |
| `hash_ffi_64k_array` | 100 KiB | 0.325, 0.410, 0.349, 0.327, 0.342, 0.357, 0.335, 0.310, 0.315, 0.300 | 0.322, 0.321, 0.326, 0.329, 0.311, 0.363, 0.297, 0.294, 0.298, 0.283 |
| `hash_ffi_64k_array` | 1 MiB | 3.642, 3.483, 3.439, 3.481, 3.472, 3.473, 3.512, 3.433, 3.516, 3.492 | 3.389, 3.365, 3.553, 3.369, 3.375, 3.384, 3.429, 3.370, 3.395, 3.345 |
| `hash_ffi_64k_array` | 10 MiB | 32.020, 30.478, 24.804, 29.076, 28.035, 27.441, 27.325, 24.203, 24.653, 18.977 | 33.819, 33.996, 29.628, 27.892, 27.844, 28.197, 26.425, 25.884, 22.019, 23.687 |
| `hash_ffi_64k_array` | 100 MiB | 210.975, 211.200, 217.813, 316.624, 317.810, 197.366, 208.864, 221.175, 212.807, 318.375 | 216.806, 229.232, 258.079, 337.633, 234.171, 220.939, 216.360, 220.820, 230.984, 338.181 |
| `hash_ffi_64k_array` | 1 GiB | 2485.374, 2447.204, 2238.877, 2532.387, 2569.754, 2442.280, 2507.200, 2742.322, 2513.682, 2346.011 | 2568.787, 2561.726, 2708.219, 2609.144, 2494.003, 2303.704, 3073.508, 3217.629, 2712.157, 2618.582 |
| `hpke_seal` | 1 KiB | 1.607, 1.557, 1.782, 1.515, 1.334, 1.356, 1.187, 1.314, 1.267, 1.264 | 0.309, 0.294, 0.275, 0.256, 0.282, 0.254, 0.274, 0.250, 0.243, 0.238 |
| `hpke_seal` | 100 KiB | 4.421, 4.604, 4.432, 4.553, 5.172, 5.489, 5.132, 4.477, 4.374, 4.469 | 0.478, 0.409, 0.500, 0.413, 0.592, 0.504, 0.497, 0.430, 0.511, 0.418 |
| `hpke_seal` | 1 MiB | 24.971, 28.366, 23.732, 25.312, 20.886, 25.286, 26.174, 25.448, 26.552, 25.894 | 1.824, 1.633, 2.348, 1.994, 1.992, 2.189, 2.674, 1.998, 2.223, 2.314 |
| `hpke_seal` | 10 MiB | 369.563, 412.107, 412.081, 403.103, 403.651, 247.495, 256.658, 271.885, 402.307, 401.363 | 50.328, 48.097, 65.566, 65.589, 68.069, 67.446, 53.742, 48.330, 67.454, 66.680 |
| `manifest_build` | 1 KiB | 0.338, 0.544, 0.283, 0.300, 0.248, 0.272, 0.308, 0.290, 0.291, 0.339 | 0.096, 0.073, 0.091, 0.056, 0.071, 0.063, 0.087, 0.051, 0.100, 0.055 |
| `manifest_build` | 100 KiB | 0.534, 0.537, 0.589, 0.572, 0.572, 0.568, 0.572, 0.656, 0.578, 0.594 | 0.467, 0.428, 0.466, 0.437, 0.454, 0.423, 0.433, 0.398, 0.430, 0.410 |
| `manifest_build` | 1 MiB | 4.143, 3.849, 3.783, 3.908, 3.503, 4.600, 4.419, 4.188, 4.006, 3.506 | 3.615, 3.786, 3.427, 3.321, 3.296, 3.178, 3.598, 3.895, 3.383, 3.302 |
| `manifest_build` | 10 MiB | 44.167, 34.177, 37.643, 34.278, 36.006, 36.496, 36.619, 37.440, 36.688, 38.780 | 42.014, 36.720, 35.735, 31.754, 34.438, 31.099, 32.884, 36.963, 34.502, 39.045 |
| `manifest_build` | 100 MiB | 356.483, 377.922, 595.619, 402.355, 365.432, 598.773, 510.980, 371.118, 387.247, 515.561 | 364.990, 369.367, 533.457, 396.300, 378.288, 416.520, 380.599, 368.191, 448.050, 585.523 |
| `manifest_build` | 1 GiB | 4457.774, 4434.662, 4405.957, 4520.707, 4462.825, 4578.091, 4473.812, 4528.218, 4671.213, 4408.741 | 4504.240, 4494.201, 4339.702, 4413.263, 4444.408, 4678.658, 4664.883, 4610.254, 4414.377, 4714.394 |
| `manifest_verify` | 1 KiB | 0.276, 0.254, 0.302, 0.380, 0.484, 0.360, 0.225, 0.283, 0.397, 0.472 | 0.082, 0.052, 0.126, 0.109, 0.135, 0.240, 0.102, 0.045, 0.093, 0.078 |
| `manifest_verify` | 100 KiB | 0.631, 0.660, 0.512, 0.557, 0.526, 0.655, 0.513, 0.713, 0.593, 0.563 | 0.496, 0.498, 0.451, 0.439, 0.476, 0.423, 0.453, 0.487, 0.487, 0.483 |
| `manifest_verify` | 1 MiB | 3.522, 3.415, 3.473, 3.573, 3.872, 4.917, 4.067, 3.750, 3.809, 4.004 | 3.451, 3.225, 3.488, 3.529, 3.411, 3.629, 4.522, 3.804, 3.657, 3.580 |
| `manifest_verify` | 10 MiB | 59.844, 59.761, 59.900, 59.934, 59.959, 59.834, 60.138, 60.473, 59.203, 47.775 | 58.362, 58.196, 58.280, 58.289, 58.460, 58.231, 58.413, 58.203, 58.381, 58.678 |
| `manifest_verify` | 100 MiB | 361.770, 366.921, 527.074, 408.261, 377.912, 558.979, 595.644, 411.200, 403.030, 474.177 | 361.347, 364.720, 586.496, 405.108, 393.185, 361.679, 394.749, 461.399, 518.305, 584.481 |
| `manifest_verify` | 1 GiB | 4287.960, 4675.895, 4427.853, 4468.420, 4228.925, 4912.585, 4671.592, 4604.672, 4165.480, 4791.942 | 4847.837, 4779.938, 4654.033, 4440.996, 4614.237, 4353.076, 4382.850, 4150.141, 4675.514, 4718.633 |
| `sha256` | 1 KiB | 0.264, 0.297, 0.236, 0.284, 0.242, 0.533, 0.395, 0.245, 0.239, 0.253 | 0.082, 0.171, 0.069, 0.048, 0.076, 0.113, 0.072, 0.052, 0.052, 0.058 |
| `sha256` | 100 KiB | 0.304, 0.355, 0.379, 0.360, 0.362, 0.485, 0.872, 0.410, 0.363, 0.350 | 0.202, 0.202, 0.246, 0.243, 0.240, 0.209, 0.263, 0.232, 0.227, 0.224 |
| `sha256` | 1 MiB | 2.596, 2.591, 2.618, 2.798, 2.594, 3.391, 3.058, 2.757, 2.527, 2.490 | 2.268, 2.326, 2.366, 2.460, 2.619, 2.778, 2.485, 2.565, 2.286, 2.140 |
| `sha256` | 10 MiB | 27.250, 27.786, 25.743, 24.827, 22.109, 17.178, 22.512, 19.509, 20.886, 31.723 | 26.538, 23.351, 25.757, 19.367, 21.501, 19.429, 17.525, 20.320, 30.912, 30.838 |
| `sha256` | 100 MiB | 232.484, 316.631, 327.020, 211.258, 202.445, 230.492, 220.289, 325.024, 320.604, 209.793 | 281.242, 311.935, 218.285, 206.795, 204.572, 202.868, 207.726, 312.022, 265.027, 214.768 |
| `sha256` | 1 GiB | 2464.707, 2571.104, 2681.299, 2176.792, 2515.822, 2432.138, 2386.182, 2624.933, 2541.292, 2214.377 | 2459.068, 2363.667, 2714.394, 2378.665, 2584.974, 2482.031, 2204.161, 2434.900, 2851.562, 2523.912 |
| `upload_memory` | 1 KiB | 0.368, 0.557, 0.272, 0.348, 0.380, 0.406, 0.325, 0.377, 0.217, 0.389 | 0.610, 0.622, 0.614, 0.523, 0.579, 0.542, 0.632, 0.463, 0.390, 0.562 |
| `upload_memory` | 100 KiB | 0.719, 0.788, 0.699, 0.667, 0.635, 0.746, 0.598, 0.532, 0.516, 0.663 | 0.944, 0.782, 0.792, 0.780, 0.930, 0.825, 0.781, 0.744, 0.720, 0.738 |
| `upload_memory` | 1 MiB | 6.555, 6.321, 6.099, 5.741, 5.164, 6.359, 6.263, 6.670, 6.155, 6.685 | 4.307, 4.337, 4.316, 4.243, 4.294, 4.485, 4.338, 4.637, 4.389, 4.260 |
| `upload_memory` | 10 MiB | 41.391, 44.830, 44.963, 57.264, 57.736, 59.092, 57.586, 58.270, 57.581, 49.440 | 29.403, 28.345, 38.105, 37.747, 38.671, 38.206, 37.946, 37.844, 37.957, 38.726 |
| `upload_memory` | 100 MiB | 321.278, 461.917, 465.190, 327.128, 315.437, 363.066, 470.717, 318.711, 343.108, 354.574 | 268.611, 259.591, 302.657, 257.268, 268.674, 263.393, 382.026, 329.462, 273.439, 241.444 |
| `verify` | 1 KiB | 0.293, 0.251, 0.219, 0.278, 0.253, 0.245, 0.269, 0.227, 0.190, 0.198 | 0.088, 0.106, 0.059, 0.035, 0.059, 0.079, 0.058, 0.037, 0.054, 0.063 |
| `verify` | 100 KiB | 0.386, 0.369, 0.293, 0.340, 0.276, 0.286, 0.308, 0.279, 0.320, 0.352 | 0.234, 0.226, 0.240, 0.222, 0.242, 0.227, 0.238, 0.243, 0.242, 0.222 |
| `verify` | 1 MiB | 2.132, 1.989, 2.040, 2.865, 2.199, 2.428, 2.251, 2.063, 1.978, 1.932 | 1.794, 1.722, 2.070, 2.505, 1.798, 1.942, 1.874, 1.883, 1.786, 1.707 |
| `verify` | 10 MiB | 19.053, 20.512, 20.249, 19.162, 21.996, 22.699, 20.396, 18.125, 23.743, 22.540 | 22.823, 19.708, 16.420, 21.147, 19.702, 17.374, 20.600, 18.754, 21.375, 23.881 |
| `verify` | 100 MiB | 279.182, 319.974, 237.639, 205.880, 216.037, 205.434, 315.809, 290.144, 252.156, 181.782 | 309.936, 310.135, 263.400, 238.469, 209.029, 199.008, 310.309, 310.371, 201.426, 176.205 |
| `verify` | 1 GiB | 2374.175, 2589.100, 2475.759, 2479.252, 2570.273, 2307.254, 2325.388, 2508.490, 2369.423, 2612.201 | 2229.043, 2444.001, 2328.164, 2208.158, 2702.934, 2516.920, 2427.640, 2435.868, 2757.212, 2427.782 |

### ANDROID

| Cenário | Tam. | Antes (10x) | Depois (10x) |
|---|---|---|---|
| `aes_open` | 1 KiB | 5.523, 0.890, 1.293, 2.894, 1.321, 1.277, 5.593, 1.265, 0.790, 4.358 | 0.030, 0.029, 0.035, 0.050, 0.078, 0.031, 0.037, 0.048, 0.030, 0.037 |
| `aes_open` | 100 KiB | 10.827, 9.484, 10.006, 10.197, 9.630, 9.027, 10.806, 7.772, 6.715, 6.760 | 0.807, 0.800, 0.929, 0.826, 0.757, 0.827, 0.736, 0.821, 0.734, 0.893 |
| `aes_open` | 1 MiB | 62.397, 69.319, 51.012, 50.621, 48.452, 52.047, 57.200, 54.178, 59.311, 76.675 | 6.525, 9.435, 6.873, 5.902, 6.789, 6.077, 6.216, 6.162, 10.018, 9.975 |
| `aes_open` | 10 MiB | 514.004, 464.462, 413.573, 411.343, 531.870, 526.052, 447.361, 424.606, 398.472, 410.323 | 72.198, 72.979, 61.149, 63.475, 72.260, 74.368, 61.465, 63.732, 65.135, 63.141 |
| `aes_seal` | 1 KiB | 2.377, 2.873, 2.000, 8.735, 3.227, 1.857, 2.560, 1.611, 1.580, 6.968 | 0.044, 0.032, 0.049, 0.032, 0.041, 0.034, 0.039, 0.033, 0.044, 0.029 |
| `aes_seal` | 100 KiB | 17.941, 20.131, 16.775, 20.749, 22.031, 25.469, 27.495, 8.997, 9.645, 6.518 | 1.273, 1.079, 0.970, 1.084, 1.662, 1.707, 0.961, 1.451, 0.922, 1.619 |
| `aes_seal` | 1 MiB | 77.891, 95.101, 81.731, 81.045, 81.740, 80.636, 80.599, 85.765, 80.467, 83.553 | 10.316, 11.352, 11.169, 10.634, 10.502, 11.339, 10.147, 10.612, 6.667, 8.243 |
| `aes_seal` | 10 MiB | 505.674, 495.570, 557.255, 460.042, 397.206, 408.734, 462.670, 519.812, 507.722, 383.299 | 57.556, 56.700, 81.846, 90.492, 61.256, 57.207, 71.335, 72.827, 72.738, 69.136 |
| `argon2id` | — | 1345.454, 1547.807, 1458.806, 1457.054, 1223.633, 1292.453, 1353.294, 4335.381, 4758.388, 4759.738 | 665.983, 609.107, 520.043, 549.036, 637.394, 624.500, 1404.386, 1837.163, 1745.779, 1607.488 |
| `blob_store_direct` | 1 KiB | 3.615, 3.252, 12.371, 10.175, 6.453, 2.386, 8.949, 2.089, 2.661, 6.055 | 26.008, 9.694, 8.048, 26.983, 9.013, 7.116, 3.250, 2.682, 6.976, 3.842 |
| `blob_store_direct` | 100 KiB | 5.224, 4.916, 4.853, 3.995, 4.556, 6.449, 9.098, 9.702, 10.411, 4.992 | 10.340, 8.369, 9.105, 6.624, 6.996, 12.990, 9.462, 10.610, 10.810, 5.687 |
| `blob_store_direct` | 1 MiB | 18.880, 25.558, 26.164, 32.283, 24.515, 24.536, 25.017, 24.467, 23.789, 24.991 | 33.528, 31.492, 28.068, 27.226, 30.130, 30.458, 28.596, 30.839, 29.287, 28.456 |
| `blob_store_direct` | 10 MiB | 152.904, 167.759, 139.799, 139.767, 126.870, 131.805, 127.613, 125.227, 151.241, 150.185 | 187.092, 190.634, 169.745, 176.499, 156.050, 151.335, 152.733, 161.862, 211.365, 221.290 |
| `blob_store_direct` | 100 MiB | 1183.188, 1224.246, 1282.592, 951.462, 1388.177, 1121.039, 1389.362, 1123.574, 1132.717, 1063.056 | 1489.130, 1479.995, 1334.666, 1618.697, 1159.946, 1834.322, 1481.455, 1707.586, 1689.043, 1574.438 |
| `blob_store_stream` | 1 KiB | 12.065, 2.474, 3.759, 2.974, 5.291, 2.426, 2.681, 6.325, 7.337, 2.272 | 2.951, 1.805, 4.827, 1.850, 11.095, 7.130, 3.430, 4.054, 1.812, 4.392 |
| `blob_store_stream` | 100 KiB | 8.529, 3.817, 5.269, 4.583, 4.535, 5.034, 6.121, 7.612, 5.121, 9.792 | 12.034, 4.664, 4.049, 4.640, 6.043, 6.133, 6.203, 6.628, 4.951, 5.890 |
| `blob_store_stream` | 1 MiB | 24.948, 23.878, 23.249, 23.081, 24.265, 22.963, 23.877, 20.984, 22.153, 16.330 | 25.881, 26.297, 26.063, 25.360, 25.112, 25.174, 24.576, 24.611, 23.911, 22.453 |
| `blob_store_stream` | 10 MiB | 150.645, 160.896, 150.326, 120.511, 150.404, 158.374, 179.048, 197.620, 222.692, 136.340 | 162.052, 178.427, 150.248, 149.317, 175.928, 181.387, 196.088, 194.855, 171.855, 166.188 |
| `blob_store_stream` | 100 MiB | 1019.165, 1332.465, 1253.781, 1246.935, 1257.626, 1035.078, 1197.785, 1421.229, 949.880, 1192.873 | 1577.734, 1181.828, 1354.678, 1292.225, 1159.785, 1547.276, 1241.174, 1171.576, 1505.255, 1284.434 |
| `copy_hash_write` | 1 KiB | 0.791, 4.225, 0.754, 0.618, 0.692, 0.902, 1.515, 0.779, 0.584, 0.672 | 0.639, 0.538, 0.497, 0.681, 0.504, 0.449, 0.544, 0.507, 0.435, 0.505 |
| `copy_hash_write` | 100 KiB | 3.007, 3.715, 2.622, 2.660, 3.739, 2.656, 2.480, 2.503, 3.271, 2.671 | 4.482, 3.446, 5.184, 3.451, 3.468, 3.358, 2.009, 3.508, 7.485, 5.620 |
| `copy_hash_write` | 1 MiB | 14.770, 14.098, 14.970, 15.426, 13.443, 17.498, 15.148, 13.787, 13.254, 14.928 | 27.404, 18.889, 16.318, 20.000, 17.391, 16.071, 16.433, 19.066, 16.615, 20.237 |
| `copy_hash_write` | 10 MiB | 157.689, 117.710, 117.189, 130.391, 141.754, 141.831, 144.292, 153.614, 144.322, 135.776 | 147.106, 144.535, 145.450, 141.963, 163.710, 162.888, 175.301, 167.860, 166.884, 241.414 |
| `copy_hash_write` | 100 MiB | 1157.815, 1221.647, 1181.455, 1199.257, 1287.608, 1115.545, 1188.532, 1319.607, 1176.920, 1345.077 | 1572.248, 1351.853, 1211.768, 1441.324, 1329.762, 1472.226, 1437.087, 1403.675, 1489.744, 1471.192 |
| `ed25519_sign` | 1 KiB | 12.549, 7.026, 6.975, 6.765, 6.457, 7.103, 7.627, 6.163, 6.817, 9.681 | 0.356, 0.394, 0.507, 0.339, 0.348, 0.347, 0.343, 0.337, 0.404, 0.326 |
| `ed25519_sign` | 100 KiB | 16.545, 19.477, 18.960, 16.103, 14.313, 13.076, 7.646, 6.575, 9.984, 6.632 | 7.488, 4.768, 18.827, 7.830, 5.214, 4.635, 5.675, 4.261, 3.727, 4.849 |
| `ed25519_sign` | 1 MiB | 43.666, 50.042, 47.352, 43.340, 40.434, 48.402, 54.635, 42.894, 46.137, 43.631 | 34.370, 38.312, 29.995, 31.999, 29.779, 29.964, 24.182, 34.062, 25.799, 26.332 |
| `ed25519_sign` | 10 MiB | 333.802, 259.188, 265.637, 296.074, 274.824, 320.816, 317.816, 259.678, 320.088, 345.463 | 248.805, 182.281, 161.835, 156.951, 192.849, 209.874, 194.477, 154.804, 212.789, 216.294 |
| `ed25519_verify` | 1 KiB | 21.582, 8.221, 7.961, 20.420, 11.085, 8.831, 11.960, 17.370, 7.917, 10.284 | 0.591, 4.739, 0.694, 0.839, 0.521, 0.485, 1.100, 0.431, 0.426, 0.406 |
| `ed25519_verify` | 100 KiB | 7.200, 6.711, 6.337, 10.518, 8.262, 12.200, 10.535, 15.959, 20.513, 9.057 | 2.998, 5.518, 2.284, 2.397, 2.057, 2.540, 2.332, 2.208, 5.846, 3.071 |
| `ed25519_verify` | 1 MiB | 27.148, 28.186, 26.640, 28.222, 28.205, 29.170, 26.431, 29.301, 31.271, 37.459 | 16.513, 15.531, 18.206, 15.655, 18.024, 15.478, 18.385, 14.674, 19.878, 18.431 |
| `ed25519_verify` | 10 MiB | 138.049, 149.344, 161.662, 146.040, 144.413, 128.202, 129.045, 176.170, 176.028, 178.111 | 97.367, 90.623, 105.298, 102.349, 86.689, 91.341, 94.235, 115.526, 115.902, 118.568 |
| `ffi_overhead` | — | 2.652, 0.549, 0.023, 0.003, 0.004, 0.003, 0.004, 0.004, 0.004, 0.003 | 7.110, 12.237, 6.187, 4.497, 4.277, 6.642, 4.912, 11.667, 3.938, 3.976 |
| `gzip_compress_random` | 1 KiB | 1.453, 5.319, 1.776, 1.463, 1.341, 1.756, 1.469, 9.362, 8.978, 1.501 | 4.608, 1.501, 2.357, 0.834, 7.262, 4.111, 1.032, 1.153, 2.658, 1.347 |
| `gzip_compress_random` | 100 KiB | 14.484, 24.235, 12.995, 17.366, 13.992, 14.086, 13.643, 13.066, 13.514, 16.838 | 18.702, 17.758, 17.450, 17.411, 17.028, 16.253, 17.675, 18.142, 17.097, 32.269 |
| `gzip_compress_random` | 1 MiB | 102.950, 114.047, 131.717, 133.147, 144.317, 156.370, 133.484, 130.179, 123.857, 187.942 | 138.361, 144.521, 167.855, 164.070, 166.608, 232.679, 172.178, 156.268, 164.535, 163.344 |
| `gzip_compress_random` | 10 MiB | 992.142, 744.487, 772.788, 758.303, 997.988, 896.711, 786.566, 818.987, 925.230, 1015.258 | 1322.089, 1126.446, 1220.851, 1040.025, 1196.603, 1231.861, 1140.072, 1217.344, 1235.987, 1048.659 |
| `gzip_compress_text` | 1 KiB | 1.385, 1.999, 5.774, 6.754, 9.822, 1.865, 10.632, 6.998, 1.434, 1.738 | 15.732, 2.124, 1.447, 0.884, 54.422, 31.332, 53.730, 0.987, 0.859, 0.796 |
| `gzip_compress_text` | 100 KiB | 2.446, 3.157, 2.489, 2.607, 2.455, 2.234, 2.568, 2.661, 3.286, 3.103 | 2.483, 1.627, 2.127, 1.902, 1.701, 1.621, 1.939, 1.529, 3.941, 1.750 |
| `gzip_compress_text` | 1 MiB | 13.761, 16.220, 15.223, 13.088, 13.480, 12.508, 13.450, 12.993, 12.195, 16.747 | 9.218, 9.585, 8.221, 7.958, 8.130, 7.853, 8.110, 7.747, 7.949, 8.096 |
| `gzip_compress_text` | 10 MiB | 105.115, 105.854, 106.754, 98.418, 103.337, 103.355, 100.232, 107.404, 113.892, 119.495 | 61.066, 64.939, 56.628, 56.896, 60.856, 61.255, 58.846, 63.877, 69.166, 75.307 |
| `gzip_decompress_random` | 1 KiB | 1.126, 1.146, 1.446, 1.041, 1.238, 0.778, 1.996, 0.822, 1.722, 0.896 | 0.633, 0.665, 0.815, 1.122, 0.637, 0.906, 0.567, 0.418, 0.904, 0.864 |
| `gzip_decompress_random` | 100 KiB | 9.996, 3.256, 2.994, 5.330, 5.181, 4.519, 2.972, 3.632, 12.174, 3.660 | 14.969, 1.323, 2.616, 8.549, 1.463, 1.390, 1.286, 1.395, 3.100, 1.424 |
| `gzip_decompress_random` | 1 MiB | 20.406, 18.873, 25.504, 19.297, 19.882, 17.275, 19.177, 15.823, 20.142, 16.679 | 6.069, 6.393, 6.339, 6.185, 5.379, 4.982, 6.002, 4.072, 6.027, 5.048 |
| `gzip_decompress_random` | 10 MiB | 126.272, 110.694, 119.669, 89.275, 84.928, 88.580, 86.444, 83.814, 81.866, 88.331 | 25.813, 25.119, 24.608, 21.854, 19.863, 21.430, 20.402, 23.740, 22.624, 19.501 |
| `gzip_decompress_text` | 1 KiB | 1.079, 1.279, 1.239, 1.284, 1.147, 0.964, 1.210, 1.054, 1.280, 1.274 | 0.688, 0.650, 1.108, 0.745, 0.842, 0.964, 0.736, 1.380, 0.932, 0.699 |
| `gzip_decompress_text` | 100 KiB | 1.999, 1.750, 1.790, 1.499, 1.425, 1.943, 2.219, 6.773, 3.381, 17.407 | 2.034, 1.511, 1.578, 1.659, 1.597, 1.981, 1.665, 1.588, 1.710, 2.602 |
| `gzip_decompress_text` | 1 MiB | 21.723, 12.536, 26.095, 10.686, 10.326, 10.568, 8.830, 8.317, 7.936, 7.097 | 7.672, 6.661, 7.883, 9.941, 12.429, 5.888, 10.703, 5.802, 5.862, 4.980 |
| `gzip_decompress_text` | 10 MiB | 27.179, 31.054, 32.370, 30.749, 31.033, 30.819, 33.395, 32.380, 28.530, 29.151 | 21.472, 19.509, 20.404, 23.347, 22.148, 20.490, 21.475, 21.378, 22.083, 19.957 |
| `hash_ffi_256k_direct` | 1 KiB | 0.363, 0.300, 0.252, 0.278, 0.490, 3.558, 0.287, 0.726, 0.557, 0.928 | 0.206, 0.229, 0.155, 0.144, 0.164, 0.144, 0.408, 0.402, 0.306, 0.183 |
| `hash_ffi_256k_direct` | 100 KiB | 1.629, 1.832, 1.391, 1.955, 1.665, 1.556, 1.500, 1.505, 1.768, 1.525 | 1.933, 2.519, 2.140, 1.652, 1.558, 1.574, 2.152, 1.824, 2.593, 3.211 |
| `hash_ffi_256k_direct` | 1 MiB | 13.460, 14.237, 14.500, 14.417, 19.139, 16.827, 15.636, 15.177, 12.155, 18.577 | 18.595, 17.856, 20.145, 19.972, 39.051, 23.831, 20.959, 21.753, 18.534, 19.907 |
| `hash_ffi_256k_direct` | 10 MiB | 124.118, 115.886, 116.369, 86.586, 88.298, 89.375, 90.831, 101.069, 92.254, 91.881 | 146.554, 141.890, 130.906, 110.009, 107.354, 112.905, 107.667, 128.866, 111.276, 112.811 |
| `hash_ffi_256k_direct` | 100 MiB | 885.308, 801.688, 994.126, 1066.098, 861.099, 874.210, 716.357, 675.524, 700.759, 658.377 | 1272.808, 1154.239, 1047.385, 984.294, 892.363, 1077.863, 870.472, 1222.815, 1193.024, 939.391 |
| `hash_ffi_64k_array` | 1 KiB | 2.613, 0.310, 0.218, 0.255, 0.550, 0.246, 0.323, 0.301, 0.222, 0.385 | 0.442, 0.332, 0.325, 0.602, 0.330, 0.288, 0.441, 0.290, 3.812, 0.378 |
| `hash_ffi_64k_array` | 100 KiB | 2.035, 2.044, 2.001, 2.131, 1.622, 1.751, 2.135, 2.315, 1.642, 2.260 | 2.285, 2.351, 19.548, 8.187, 2.048, 1.763, 2.140, 2.424, 2.171, 2.354 |
| `hash_ffi_64k_array` | 1 MiB | 18.812, 13.860, 13.899, 13.209, 12.978, 14.674, 12.595, 13.466, 14.474, 13.828 | 24.782, 21.198, 21.140, 19.426, 22.129, 17.436, 27.546, 23.306, 20.966, 22.041 |
| `hash_ffi_64k_array` | 10 MiB | 126.025, 140.002, 151.761, 91.475, 90.658, 92.689, 100.540, 91.208, 93.830, 116.353 | 165.392, 187.499, 177.151, 112.219, 116.346, 120.262, 112.997, 111.471, 116.006, 126.770 |
| `hash_ffi_64k_array` | 100 MiB | 1235.280, 936.542, 1050.089, 1077.104, 786.609, 795.629, 720.537, 689.470, 767.942, 929.159 | 1713.287, 1373.999, 1348.621, 877.232, 903.063, 1241.508, 1069.911, 1257.251, 1446.970, 963.016 |
| `hpke_seal` | 1 KiB | 12.255, 14.381, 20.699, 17.196, 20.148, 16.179, 21.037, 28.238, 27.769, 11.725 | 0.718, 0.673, 2.796, 0.990, 0.696, 0.877, 1.226, 1.629, 1.559, 0.742 |
| `hpke_seal` | 100 KiB | 23.400, 60.178, 19.751, 31.755, 29.950, 44.282, 40.598, 18.736, 23.354, 31.117 | 2.079, 16.878, 11.256, 4.721, 2.116, 1.809, 1.903, 1.992, 2.489, 2.672 |
| `hpke_seal` | 1 MiB | 89.884, 98.112, 88.654, 85.646, 79.488, 86.519, 78.411, 75.319, 79.500, 77.556 | 40.109, 11.112, 10.593, 11.698, 10.935, 10.195, 10.059, 9.915, 10.529, 10.822 |
| `hpke_seal` | 10 MiB | 466.283, 399.709, 397.540, 411.360, 418.205, 538.659, 458.286, 398.025, 378.269, 390.809 | 77.564, 72.575, 73.449, 73.968, 91.536, 90.903, 100.292, 85.247, 67.990, 72.811 |
| `manifest_build` | 1 KiB | 0.674, 0.397, 0.438, 0.534, 0.386, 0.953, 0.424, 0.483, 0.554, 0.506 | 0.516, 0.269, 0.312, 0.235, 0.194, 0.189, 0.180, 0.163, 0.201, 3.608 |
| `manifest_build` | 100 KiB | 3.726, 3.488, 6.804, 5.870, 4.442, 3.960, 4.434, 5.167, 4.331, 4.074 | 5.963, 5.203, 9.292, 5.900, 11.728, 5.476, 12.561, 7.752, 4.106, 4.067 |
| `manifest_build` | 1 MiB | 29.416, 25.224, 23.169, 26.078, 24.353, 24.963, 28.057, 34.293, 39.303, 105.183 | 47.173, 29.427, 56.007, 38.280, 35.939, 39.957, 33.801, 57.261, 91.730, 131.434 |
| `manifest_build` | 10 MiB | 190.853, 225.744, 260.620, 201.417, 192.268, 179.230, 186.864, 244.483, 231.774, 174.368 | 282.836, 302.409, 258.439, 250.471, 236.925, 236.525, 240.282, 281.899, 286.764, 225.188 |
| `manifest_build` | 100 MiB | 1844.793, 2119.007, 1928.248, 2108.287, 1749.082, 2164.276, 1848.021, 2096.223, 1743.055, 2047.564 | 2526.793, 2794.212, 2648.486, 2860.045, 2452.736, 2928.416, 2240.215, 2678.877, 2287.544, 2598.548 |
| `manifest_verify` | 1 KiB | 4.415, 0.372, 0.386, 0.417, 0.403, 0.412, 0.376, 0.375, 0.370, 6.725 | 0.188, 0.197, 1.536, 0.160, 0.212, 0.170, 0.180, 0.163, 1.998, 0.257 |
| `manifest_verify` | 100 KiB | 3.947, 4.494, 3.990, 3.909, 3.491, 3.607, 3.630, 3.547, 3.493, 3.596 | 3.719, 3.695, 4.489, 3.685, 3.533, 4.134, 3.715, 3.573, 3.581, 4.030 |
| `manifest_verify` | 1 MiB | 92.278, 84.836, 55.439, 46.669, 61.695, 65.771, 46.994, 30.549, 31.735, 29.781 | 74.262, 87.205, 59.588, 61.848, 74.215, 85.291, 71.234, 72.644, 36.257, 37.120 |
| `manifest_verify` | 10 MiB | 244.049, 205.317, 195.803, 199.628, 190.745, 200.195, 218.566, 241.688, 213.893, 317.430 | 321.494, 310.461, 242.602, 227.515, 221.169, 237.996, 322.670, 312.041, 309.180, 401.904 |
| `manifest_verify` | 100 MiB | 2203.309, 1998.199, 1751.688, 1979.588, 2291.715, 1879.270, 1667.332, 1631.554, 1873.808, 1774.569 | 2965.581, 3887.943, 2288.618, 2313.158, 2465.780, 2397.499, 2324.523, 2309.022, 2292.015, 2385.534 |
| `sha256` | 1 KiB | 2.931, 0.371, 0.339, 0.368, 0.321, 0.326, 1.851, 0.421, 3.103, 0.542 | 0.175, 0.135, 0.140, 0.141, 0.161, 0.135, 0.226, 0.152, 0.202, 2.269 |
| `sha256` | 100 KiB | 2.144, 3.347, 4.974, 3.113, 3.023, 8.814, 5.387, 5.882, 2.329, 2.538 | 3.180, 3.106, 23.732, 7.752, 3.378, 9.696, 2.767, 4.565, 3.574, 4.094 |
| `sha256` | 1 MiB | 20.071, 22.272, 20.984, 18.010, 17.349, 18.993, 37.242, 82.759, 75.411, 26.897 | 38.734, 47.491, 32.110, 28.579, 27.977, 28.760, 49.758, 82.158, 25.876, 37.622 |
| `sha256` | 10 MiB | 118.564, 125.523, 122.271, 134.736, 140.460, 143.012, 146.843, 116.648, 111.071, 106.446 | 168.356, 174.051, 158.370, 157.664, 174.981, 178.161, 151.959, 180.307, 141.664, 151.083 |
| `sha256` | 100 MiB | 865.319, 898.972, 1137.238, 1049.393, 1060.353, 953.010, 1152.701, 1026.722, 1087.443, 1161.036 | 1344.426, 1188.779, 1293.401, 1334.481, 1464.573, 1135.832, 1474.805, 1379.666, 1392.271, 1357.022 |
| `upload_memory` | 1 KiB | 4.949, 7.877, 1.711, 3.673, 4.466, 3.389, 4.165, 2.245, 4.131, 1.512 | 2.287, 1.383, 2.013, 2.693, 5.547, 1.483, 3.262, 3.112, 5.107, 2.902 |
| `upload_memory` | 100 KiB | 6.060, 9.638, 7.038, 3.198, 3.789, 3.859, 4.817, 5.247, 4.483, 4.888 | 6.644, 11.766, 5.748, 4.610, 5.161, 5.583, 6.551, 7.033, 7.037, 5.911 |
| `upload_memory` | 1 MiB | 18.044, 20.416, 19.815, 19.910, 19.603, 27.387, 26.550, 25.947, 26.243, 28.145 | 20.553, 22.126, 17.709, 27.511, 19.566, 21.847, 24.682, 24.496, 25.053, 27.905 |
| `upload_memory` | 10 MiB | 169.211, 195.018, 215.245, 168.455, 174.152, 154.190, 154.334, 141.638, 132.625, 198.322 | 184.336, 221.883, 180.519, 165.950, 161.289, 164.833, 156.926, 147.735, 148.615, 176.973 |
| `verify` | 1 KiB | 0.310, 0.403, 0.291, 0.355, 0.304, 1.269, 0.658, 0.309, 2.561, 3.413 | 0.163, 0.092, 0.182, 0.116, 0.166, 0.372, 0.137, 0.466, 0.162, 0.329 |
| `verify` | 100 KiB | 4.379, 1.954, 2.348, 2.761, 9.813, 11.325, 7.631, 6.899, 7.829, 2.405 | 2.860, 3.528, 2.892, 3.712, 7.050, 2.018, 6.542, 4.749, 7.893, 7.823 |
| `verify` | 1 MiB | 18.147, 35.423, 11.667, 18.718, 16.328, 42.559, 18.493, 18.411, 17.561, 15.756 | 21.287, 34.300, 26.611, 31.314, 34.404, 35.603, 20.153, 19.274, 19.117, 18.120 |
| `verify` | 10 MiB | 121.828, 118.512, 110.930, 101.259, 100.587, 105.017, 103.859, 105.737, 104.804, 164.934 | 152.253, 131.118, 128.218, 119.690, 131.983, 127.233, 141.640, 152.122, 130.448, 156.792 |
| `verify` | 100 MiB | 1139.690, 1167.148, 1207.265, 1110.899, 1039.616, 1128.863, 1151.287, 1157.777, 1200.330, 1151.464 | 1213.222, 1293.036, 1437.554, 1201.409, 1284.167, 1498.464, 1423.528, 1432.203, 1523.742, 1322.537 |

## Métodos de comunicação (Linux, loopback, 10 execuções por cenário)

Arquivo bruto: `linux-net.csv` (latência: µs/mensagem; throughput: MiB/s; CPU e pico de RSS em ms/KB).

| Protocolo | Workload | Tam. | Média | CPU (ms) | Pico RSS (KB) | Verificado |
|---|---|---|---:|---:|---:|---|
| `grpc` | latency | 1 KiB | 41587.91 µs | 219.0 | 6924 | 10/10 |
| `grpc` | throughput | 1 KiB | 0.5 MiB/s | 2.0 | 8843 | 10/10 |
| `grpc` | throughput | 100 KiB | 34.1 MiB/s | 4.0 | 9946 | 10/10 |
| `grpc` | throughput | 1 MiB | 54.3 MiB/s | 13.0 | 16021 | 10/10 |
| `grpc` | throughput | 10 MiB | 84.7 MiB/s | 72.0 | 32009 | 10/10 |
| `grpc` | throughput | 100 MiB | 27.5 MiB/s | 900.0 | 48266 | 10/10 |
| `http1` | latency | 1 KiB | 111.71 µs | 24.0 | 6128 | 10/10 |
| `http1` | throughput | 1 KiB | 0.0 MiB/s | 0.0 | 6328 | 10/10 |
| `http1` | throughput | 100 KiB | 63.5 MiB/s | 1.0 | 6521 | 10/10 |
| `http1` | throughput | 1 MiB | 182.5 MiB/s | 7.0 | 9783 | 10/10 |
| `http1` | throughput | 10 MiB | 267.6 MiB/s | 48.0 | 12654 | 10/10 |
| `http1` | throughput | 100 MiB | 283.3 MiB/s | 490.0 | 14825 | 10/10 |
| `http1` | throughput | 1 GiB | 285.2 MiB/s | 4805.0 | 21077 | 10/10 |
| `http2` | latency | 1 KiB | 41463.90 µs | 145.0 | 6798 | 10/10 |
| `http2` | throughput | 1 KiB | 0.0 MiB/s | 1.0 | 6795 | 10/10 |
| `http2` | throughput | 100 KiB | 62.4 MiB/s | 2.0 | 7368 | 10/10 |
| `http2` | throughput | 1 MiB | 22.3 MiB/s | 8.0 | 12564 | 10/10 |
| `http2` | throughput | 10 MiB | 116.0 MiB/s | 59.0 | 20764 | 10/10 |
| `http2` | throughput | 100 MiB | 131.9 MiB/s | 757.0 | 24168 | 10/10 |
| `http2` | throughput | 1 GiB | 118.6 MiB/s | 7339.0 | 26367 | 10/10 |
| `quic` | latency | 1 KiB | 191.34 µs | 55.0 | 7482 | 10/10 |
| `quic` | throughput | 1 KiB | 2.0 MiB/s | 2.0 | 9300 | 10/10 |
| `quic` | throughput | 100 KiB | 63.8 MiB/s | 3.0 | 9918 | 10/10 |
| `quic` | throughput | 1 MiB | 118.8 MiB/s | 19.0 | 12384 | 10/10 |
| `quic` | throughput | 10 MiB | 171.7 MiB/s | 181.0 | 15098 | 10/10 |
| `quic` | throughput | 100 MiB | 187.8 MiB/s | 1587.0 | 17563 | 10/10 |
| `quic` | throughput | 1 GiB | 178.6 MiB/s | 16743.0 | 19179 | 10/10 |
| `websocket` | latency | 1 KiB | 56.34 µs | 8.0 | 6012 | 10/10 |
| `websocket` | throughput | 1 KiB | 0.0 MiB/s | 2.0 | 7007 | 10/10 |
| `websocket` | throughput | 100 KiB | 55.5 MiB/s | 3.0 | 7648 | 10/10 |
| `websocket` | throughput | 1 MiB | 56.7 MiB/s | 13.0 | 13902 | 10/10 |
| `websocket` | throughput | 10 MiB | 184.1 MiB/s | 74.0 | 14900 | 10/10 |
| `websocket` | throughput | 100 MiB | 203.3 MiB/s | 685.0 | 15442 | 10/10 |
| `websocket` | throughput | 1 GiB | 222.7 MiB/s | 6415.0 | 15374 | 10/10 |

### Execuções individuais (latência µs por mensagem ou throughput MiB/s)

| Protocolo | Workload | Tam. | Execuções 1..10 |
|---|---|---|---|
| `grpc` | latency | 1 KiB | 41548.84, 41508.85, 41617.36, 41648.23, 41653.46, 41657.60, 41433.85, 41523.28, 41494.28, 41793.39 |
| `grpc` | throughput | 1 KiB | 0.58, 0.62, 0.36, 0.68, 0.23, 0.26, 0.42, 0.54, 0.29, 0.64 |
| `grpc` | throughput | 100 KiB | 46.73, 50.43, 24.22, 26.10, 45.76, 2.25, 27.39, 25.73, 44.95, 47.60 |
| `grpc` | throughput | 1 MiB | 74.40, 20.08, 94.07, 79.68, 18.54, 21.19, 21.01, 98.56, 21.82, 93.62 |
| `grpc` | throughput | 10 MiB | 99.09, 180.91, 58.34, 108.67, 48.77, 41.07, 40.06, 113.23, 39.09, 117.88 |
| `grpc` | throughput | 100 MiB | 29.13, 26.52, 27.07, 27.73, 27.81, 25.91, 26.18, 26.14, 28.41, 30.00 |
| `http1` | latency | 1 KiB | 120.52, 149.17, 105.55, 120.17, 111.02, 120.51, 101.34, 92.52, 101.36, 94.93 |
| `http1` | throughput | 1 KiB | 0.02, 0.02, 0.02, 0.02, 0.02, 0.02, 0.02, 0.02, 0.02, 0.02 |
| `http1` | throughput | 100 KiB | 2.33, 2.36, 71.48, 103.12, 76.42, 92.79, 102.36, 2.38, 91.87, 89.52 |
| `http1` | throughput | 1 MiB | 150.19, 190.68, 161.04, 182.30, 194.08, 187.47, 185.43, 192.88, 199.87, 181.25 |
| `http1` | throughput | 10 MiB | 225.98, 236.38, 219.75, 234.91, 227.24, 276.53, 346.57, 302.26, 284.41, 321.59 |
| `http1` | throughput | 100 MiB | 268.40, 233.26, 234.66, 256.54, 295.25, 318.77, 330.37, 306.33, 328.36, 261.43 |
| `http1` | throughput | 1 GiB | 301.82, 275.55, 279.27, 279.28, 285.74, 283.49, 284.38, 283.69, 289.66, 288.69 |
| `http2` | latency | 1 KiB | 41320.18, 41512.44, 41334.01, 41531.70, 41579.42, 41452.48, 41542.13, 41303.29, 41591.36, 41471.94 |
| `http2` | throughput | 1 KiB | 0.02, 0.02, 0.02, 0.02, 0.02, 0.02, 0.02, 0.02, 0.02, 0.02 |
| `http2` | throughput | 100 KiB | 63.79, 74.16, 73.11, 83.59, 95.55, 81.63, 84.76, 2.34, 2.31, 62.47 |
| `http2` | throughput | 1 MiB | 21.83, 21.41, 22.43, 22.32, 22.34, 21.04, 22.94, 22.33, 23.40, 22.82 |
| `http2` | throughput | 10 MiB | 156.25, 134.66, 92.44, 89.81, 92.56, 85.78, 138.13, 142.90, 139.50, 88.12 |
| `http2` | throughput | 100 MiB | 119.50, 255.25, 132.70, 87.71, 152.34, 128.42, 131.68, 109.08, 114.72, 87.43 |
| `http2` | throughput | 1 GiB | 118.00, 116.33, 122.80, 121.24, 117.53, 106.16, 106.72, 118.65, 112.96, 145.51 |
| `quic` | latency | 1 KiB | 219.39, 220.38, 215.08, 211.94, 208.49, 215.58, 202.64, 175.95, 127.62, 116.34 |
| `quic` | throughput | 1 KiB | 2.45, 0.76, 2.14, 2.51, 1.24, 1.50, 1.52, 2.23, 2.36, 2.96 |
| `quic` | throughput | 100 KiB | 49.10, 66.34, 67.24, 60.52, 56.74, 63.86, 64.35, 63.02, 79.81, 67.51 |
| `quic` | throughput | 1 MiB | 143.02, 150.14, 102.09, 110.07, 113.79, 130.84, 116.98, 108.43, 106.18, 106.45 |
| `quic` | throughput | 10 MiB | 191.34, 174.53, 172.04, 153.66, 148.12, 147.93, 158.08, 166.58, 184.29, 220.11 |
| `quic` | throughput | 100 MiB | 145.44, 184.82, 205.91, 204.91, 187.26, 161.52, 172.71, 212.45, 190.51, 212.06 |
| `quic` | throughput | 1 GiB | 178.44, 170.90, 174.67, 180.29, 179.91, 184.89, 173.58, 181.12, 179.98, 182.30 |
| `websocket` | latency | 1 KiB | 45.64, 43.68, 57.61, 64.38, 83.44, 82.45, 50.50, 42.11, 44.17, 49.45 |
| `websocket` | throughput | 1 KiB | 0.02, 0.02, 0.02, 0.02, 0.02, 0.02, 0.02, 0.02, 0.02, 0.02 |
| `websocket` | throughput | 100 KiB | 36.14, 63.38, 62.44, 76.53, 2.33, 51.47, 57.45, 55.75, 78.97, 71.03 |
| `websocket` | throughput | 1 MiB | 62.16, 85.21, 73.35, 75.65, 85.48, 20.95, 21.15, 20.36, 21.29, 101.70 |
| `websocket` | throughput | 10 MiB | 155.78, 181.77, 174.65, 177.91, 172.10, 170.21, 180.22, 209.54, 222.76, 195.83 |
| `websocket` | throughput | 100 MiB | 197.10, 178.81, 188.10, 224.29, 226.97, 233.92, 203.48, 176.47, 177.96, 226.22 |
| `websocket` | throughput | 1 GiB | 220.59, 209.83, 209.64, 233.98, 221.65, 235.39, 224.35, 227.72, 220.09, 223.94 |

## Transferência multifonte (Linux, loopback, blocos de 1 MiB, concorrência 4)

Arquivo bruto: `linux-multisource.csv`.

| Workload | Fontes | Tam. | Throughput médio (MiB/s) | Tempo (ms) | CPU (ms) | Pico RSS (KB) | Retries médios | Verificado |
|---|---:|---|---:|---:|---:|---:|---:|---|
| failover | 2 | 1 KiB | 1.4 | 0.7 | 0.0 | 5376 | 0.0 | 10/10 |
| failover | 2 | 100 KiB | 54.7 | 1.8 | 2.0 | 6160 | 0.0 | 10/10 |
| failover | 2 | 1 MiB | 97.2 | 10.3 | 13.0 | 11966 | 0.0 | 10/10 |
| failover | 2 | 10 MiB | 297.2 | 33.9 | 104.0 | 31618 | 2.0 | 10/10 |
| failover | 2 | 100 MiB | 302.9 | 334.1 | 1128.0 | 31667 | 17.0 | 10/10 |
| failover | 2 | 1 GiB | 282.8 | 3838.3 | 12415.0 | 45615 | 171.0 | 10/10 |
| relay_encrypted | 1 | 1 KiB | 2.0 | 0.5 | 1.0 | 5383 | 0.0 | 10/10 |
| relay_encrypted | 1 | 100 KiB | 83.4 | 1.2 | 0.0 | 6389 | 0.0 | 10/10 |
| relay_encrypted | 1 | 1 MiB | 106.6 | 9.4 | 10.0 | 14443 | 0.0 | 10/10 |
| relay_encrypted | 1 | 10 MiB | 294.0 | 34.1 | 105.0 | 37470 | 0.0 | 10/10 |
| relay_encrypted | 1 | 100 MiB | 317.8 | 315.2 | 1040.0 | 136316 | 0.0 | 10/10 |
| relay_encrypted | 1 | 1 GiB | 305.0 | 3358.8 | 11019.0 | 1084506 | 0.0 | 10/10 |
| resume | 1 | 1 KiB | 1.1 | 0.6 | 0.0 | 5394 | 0.0 | 10/10 |
| resume | 1 | 100 KiB | 36.9 | 1.4 | 2.0 | 5988 | 0.0 | 10/10 |
| resume | 1 | 1 MiB | 56.3 | 9.0 | 11.0 | 12275 | 0.0 | 10/10 |
| resume | 1 | 10 MiB | 154.8 | 32.4 | 64.0 | 27057 | 0.0 | 10/10 |
| resume | 1 | 100 MiB | 67.7 | 749.2 | 765.0 | 25370 | 0.0 | 10/10 |
| resume | 1 | 1 GiB | 136.1 | 3778.0 | 8609.0 | 40276 | 0.0 | 10/10 |
| single | 1 | 1 KiB | 1.6 | 0.6 | 0.0 | 5405 | 0.0 | 10/10 |
| single | 1 | 100 KiB | 83.2 | 1.3 | 1.0 | 6270 | 0.0 | 10/10 |
| single | 1 | 1 MiB | 140.0 | 7.3 | 10.0 | 10886 | 0.0 | 10/10 |
| single | 1 | 10 MiB | 357.1 | 28.2 | 88.0 | 29455 | 0.0 | 10/10 |
| single | 1 | 100 MiB | 334.4 | 302.5 | 1076.0 | 32232 | 0.0 | 10/10 |
| single | 1 | 1 GiB | 308.6 | 3320.4 | 12161.0 | 34974 | 0.0 | 10/10 |
| three | 3 | 1 KiB | 2.5 | 0.5 | 1.0 | 5563 | 0.0 | 10/10 |
| three | 3 | 100 KiB | 83.1 | 1.2 | 1.0 | 6347 | 0.0 | 10/10 |
| three | 3 | 1 MiB | 150.3 | 6.9 | 9.0 | 11503 | 0.0 | 10/10 |
| three | 3 | 10 MiB | 312.5 | 32.3 | 102.0 | 29573 | 0.0 | 10/10 |
| three | 3 | 100 MiB | 373.7 | 268.4 | 970.0 | 34833 | 0.0 | 10/10 |
| three | 3 | 1 GiB | 324.3 | 3159.0 | 11700.0 | 41456 | 0.0 | 10/10 |
| two | 2 | 1 KiB | 3.6 | 0.3 | 1.0 | 5438 | 0.0 | 10/10 |
| two | 2 | 100 KiB | 111.0 | 0.9 | 2.0 | 6307 | 0.0 | 10/10 |
| two | 2 | 1 MiB | 140.5 | 7.2 | 7.0 | 11418 | 0.0 | 10/10 |
| two | 2 | 10 MiB | 356.2 | 28.2 | 88.0 | 25915 | 0.0 | 10/10 |
| two | 2 | 100 MiB | 361.0 | 278.5 | 1007.0 | 33013 | 0.0 | 10/10 |
| two | 2 | 1 GiB | 318.1 | 3219.7 | 11957.0 | 36675 | 0.0 | 10/10 |

### Execuções individuais (throughput MiB/s)

| Workload | Fontes | Tam. | Execuções 1..10 |
|---|---:|---|---|
| failover | 2 | 1 KiB | 1.2, 1.4, 1.4, 1.4, 1.1, 1.4, 1.3, 1.3, 1.6, 1.5 |
| failover | 2 | 100 KiB | 39.8, 50.4, 55.7, 62.2, 59.9, 51.1, 54.3, 52.4, 61.3, 59.4 |
| failover | 2 | 1 MiB | 85.7, 91.0, 94.0, 92.1, 92.3, 94.7, 103.6, 106.9, 100.5, 111.6 |
| failover | 2 | 10 MiB | 274.2, 294.1, 320.9, 287.8, 252.4, 281.8, 299.1, 343.2, 311.3, 306.9 |
| failover | 2 | 100 MiB | 282.5, 286.6, 329.3, 318.0, 300.6, 271.4, 238.2, 347.9, 332.5, 321.6 |
| failover | 2 | 1 GiB | 323.0, 312.4, 146.6, 213.7, 313.4, 325.7, 311.4, 289.0, 294.0, 298.5 |
| relay_encrypted | 1 | 1 KiB | 2.7, 1.7, 1.7, 1.7, 2.1, 1.9, 1.6, 2.5, 1.9, 2.2 |
| relay_encrypted | 1 | 100 KiB | 79.9, 89.1, 76.3, 80.9, 63.4, 70.9, 77.5, 81.8, 98.5, 116.0 |
| relay_encrypted | 1 | 1 MiB | 104.9, 115.2, 117.6, 105.2, 109.8, 94.2, 99.7, 92.9, 115.6, 111.5 |
| relay_encrypted | 1 | 10 MiB | 274.5, 310.3, 307.8, 308.2, 303.0, 283.5, 273.9, 308.8, 266.5, 303.8 |
| relay_encrypted | 1 | 100 MiB | 321.7, 320.7, 319.6, 325.2, 290.7, 301.6, 321.4, 337.7, 318.0, 321.2 |
| relay_encrypted | 1 | 1 GiB | 290.2, 306.4, 312.9, 309.2, 307.3, 303.3, 297.9, 310.1, 304.2, 308.5 |
| resume | 1 | 1 KiB | 0.7, 0.8, 0.6, 0.7, 0.6, 1.7, 1.5, 1.8, 1.2, 1.0 |
| resume | 1 | 100 KiB | 45.5, 45.6, 18.0, 28.5, 33.0, 47.1, 29.9, 36.3, 46.3, 38.3 |
| resume | 1 | 1 MiB | 60.1, 48.6, 60.1, 52.9, 61.6, 53.0, 58.5, 66.5, 46.8, 54.7 |
| resume | 1 | 10 MiB | 160.4, 139.2, 158.3, 149.6, 164.8, 169.4, 158.8, 146.6, 144.2, 156.6 |
| resume | 1 | 100 MiB | 71.2, 62.4, 70.2, 86.6, 67.8, 63.4, 68.7, 59.9, 54.9, 71.5 |
| resume | 1 | 1 GiB | 129.8, 115.1, 129.2, 135.0, 138.6, 145.5, 141.7, 144.8, 140.8, 140.8 |
| single | 1 | 1 KiB | 1.8, 2.2, 1.9, 1.7, 1.9, 1.2, 1.7, 1.2, 1.6, 1.2 |
| single | 1 | 100 KiB | 93.2, 110.4, 106.4, 92.5, 94.2, 71.9, 52.5, 50.8, 66.4, 93.5 |
| single | 1 | 1 MiB | 172.4, 164.4, 117.3, 139.8, 151.2, 157.9, 137.0, 99.1, 125.8, 135.1 |
| single | 1 | 10 MiB | 333.9, 309.2, 400.4, 326.3, 381.1, 351.3, 337.0, 390.6, 356.3, 384.5 |
| single | 1 | 100 MiB | 328.3, 340.1, 363.4, 363.9, 348.3, 337.9, 343.7, 244.7, 336.5, 337.2 |
| single | 1 | 1 GiB | 305.0, 300.4, 299.2, 315.3, 308.7, 320.2, 300.4, 315.3, 303.2, 318.2 |
| three | 3 | 1 KiB | 1.4, 1.6, 1.7, 2.0, 1.7, 2.5, 3.0, 2.6, 3.1, 5.0 |
| three | 3 | 100 KiB | 74.4, 54.3, 82.2, 51.8, 90.4, 89.0, 91.1, 94.7, 93.2, 109.7 |
| three | 3 | 1 MiB | 200.5, 173.9, 179.7, 113.3, 148.4, 137.7, 163.3, 121.6, 113.2, 151.1 |
| three | 3 | 10 MiB | 417.8, 313.7, 295.8, 296.2, 309.5, 280.8, 295.3, 304.1, 309.4, 302.8 |
| three | 3 | 100 MiB | 375.9, 359.4, 395.4, 339.1, 377.4, 359.7, 395.1, 407.3, 369.8, 357.6 |
| three | 3 | 1 GiB | 332.7, 335.0, 325.1, 314.1, 327.2, 323.0, 331.4, 314.8, 319.7, 320.2 |
| two | 2 | 1 KiB | 2.9, 2.3, 3.6, 4.1, 4.7, 3.5, 3.1, 3.5, 4.2, 3.9 |
| two | 2 | 100 KiB | 97.1, 115.8, 103.2, 121.4, 115.7, 119.2, 111.5, 110.8, 95.3, 119.9 |
| two | 2 | 1 MiB | 145.7, 131.3, 158.5, 167.3, 154.7, 115.7, 128.5, 146.8, 141.1, 115.9 |
| two | 2 | 10 MiB | 350.0, 398.7, 339.2, 388.1, 326.9, 355.1, 372.0, 356.9, 351.3, 324.0 |
| two | 2 | 100 MiB | 413.6, 382.3, 339.6, 365.4, 389.1, 362.1, 337.4, 364.4, 323.6, 332.9 |
| two | 2 | 1 GiB | 320.0, 320.4, 316.6, 319.0, 318.7, 319.4, 319.3, 316.3, 317.1, 313.7 |


## Dispositivo Android físico (CPH2743, arm64-v8a, Android 16 / API 36)

Execução em 2026-12-19 no celular físico conectado (`9aa19d81`), via `dalvikvm`/`app_process` em `/data/local/tmp/atena-bench`, com a mesma suíte de 10 execuções + aquecimento. Para 100 MiB foi usado `-Xmx1g` no processo de benchmark porque o limite padrão de heap (256 MiB) impedia a alocação única do baseline `upload_memory` e dos buffers de 100 MiB no caminho "before". Arquivo bruto: `android-device-jvm.csv`; resumo: `android-device-summary.json`.

| Componente | Alternativa | Tam. | Média antes (± DP) | Média depois (± DP) | Ganho | CPU (ms) | Pico RAM (KB) | FFI | Decisão |
|---|---|---|---:|---:|---:|---:|---:|---:|---|
| `aes_open` | Rust | 1 KiB | 0.61 ± 0.10 | 0.02 ± 0.01 | 97.3% | 1.0→3.0 | 135605→135864 | 0→1 | Migrado para Rust |
| `aes_open` | Rust | 100 KiB | 2.97 ± 0.88 | 0.31 ± 0.02 | 89.7% | 5.0→0.0 | 146684→146581 | 0→1 | Migrado para Rust |
| `aes_open` | Rust | 1 MiB | 22.01 ± 1.96 | 2.92 ± 0.14 | 86.7% | 27.0→5.0 | 153551→152645 | 0→1 | Migrado para Rust |
| `aes_open` | Rust | 10 MiB | 209.84 ± 3.13 | 25.51 ± 1.06 | 87.8% | 224.0→27.0 | 260573→262250 | 0→1 | Migrado para Rust |
| `aes_open` | Rust | 100 MiB | 2142.89 ± 167.90 | 239.65 ± 6.88 | 88.8% | 2134.0→272.0 | 627274→746395 | 0→1 | Migrado para Rust |
| `aes_seal` | Rust | 1 KiB | 0.59 ± 0.08 | 0.01 ± 0.01 | 98.2% | 2.0→0.0 | 135390→135376 | 0→1 | Migrado para Rust |
| `aes_seal` | Rust | 100 KiB | 3.39 ± 0.94 | 0.32 ± 0.02 | 90.7% | 4.0→1.0 | 140027→139921 | 0→1 | Migrado para Rust |
| `aes_seal` | Rust | 1 MiB | 21.10 ± 2.34 | 2.83 ± 0.13 | 86.6% | 24.0→7.0 | 151338→149401 | 0→1 | Migrado para Rust |
| `aes_seal` | Rust | 10 MiB | 199.89 ± 4.77 | 25.31 ± 1.09 | 87.3% | 214.0→31.0 | 239409→237468 | 0→1 | Migrado para Rust |
| `aes_seal` | Rust | 100 MiB | 2027.66 ± 70.79 | 242.35 ± 7.71 | 88.0% | 2062.0→270.0 | 642063→756556 | 0→1 | Migrado para Rust |
| `argon2id` | Rust | — | 644.13 ± 12.77 | 202.28 ± 2.79 | 68.6% | 675.0→197.0 | 285340→286253 | 0→1 | Migrado para Rust |
| `blob_store_direct` | Rust | 1 KiB | 0.66 ± 0.74 | 1.12 ± 1.42 | -70.6% | 1.0→1.0 | 139028→138978 | 0→3 | Descartado / manter Kotlin |
| `blob_store_direct` | Rust | 100 KiB | 0.67 ± 0.10 | 1.00 ± 0.22 | -48.8% | 0.0→1.0 | 136878→137304 | 0→3 | Descartado / manter Kotlin |
| `blob_store_direct` | Rust | 1 MiB | 2.48 ± 0.15 | 4.38 ± 1.98 | -76.6% | 3.0→3.0 | 144096→144308 | 0→6 | Descartado / manter Kotlin |
| `blob_store_direct` | Rust | 10 MiB | 20.45 ± 0.15 | 28.12 ± 0.43 | -37.5% | 19.0→27.0 | 149083→149176 | 0→42 | Descartado / manter Kotlin |
| `blob_store_direct` | Rust | 100 MiB | 214.33 ± 7.05 | 289.37 ± 8.88 | -35.0% | 211.0→283.0 | 175843→175937 | 0→402 | Descartado / manter Kotlin |
| `blob_store_stream` | Rust | 1 KiB | 0.36 ± 0.04 | 0.36 ± 0.04 | 0.7% | 2.0→0.0 | 132078→132058 | 0→3 | Descartado / manter Kotlin |
| `blob_store_stream` | Rust | 100 KiB | 0.59 ± 0.07 | 0.62 ± 0.05 | -5.5% | 1.0→1.0 | 139530→139518 | 0→3 | Descartado / manter Kotlin |
| `blob_store_stream` | Rust | 1 MiB | 2.35 ± 0.09 | 2.35 ± 0.05 | -0.2% | 1.0→4.0 | 138958→139050 | 0→6 | Descartado / manter Kotlin |
| `blob_store_stream` | Rust | 10 MiB | 20.31 ± 0.20 | 19.74 ± 1.69 | 2.8% | 18.0→24.0 | 137510→138958 | 0→42 | Descartado / manter Kotlin |
| `blob_store_stream` | Rust | 100 MiB | 210.83 ± 1.80 | 196.03 ± 1.27 | 7.0% | 209.0→192.0 | 181008→181100 | 0→402 | Descartado / manter Kotlin |
| `copy_hash_write` | Rust | 1 KiB | 0.18 ± 0.01 | 0.14 ± 0.01 | 22.2% | 0.0→0.0 | 132757→132750 | 0→1 | Descartado / manter Kotlin |
| `copy_hash_write` | Rust | 100 KiB | 0.42 ± 0.04 | 0.45 ± 0.02 | -6.2% | 1.0→1.0 | 140707→140655 | 0→1 | Descartado / manter Kotlin |
| `copy_hash_write` | Rust | 1 MiB | 2.12 ± 0.10 | 2.25 ± 0.29 | -5.8% | 7.0→2.0 | 141924→142432 | 0→1 | Descartado / manter Kotlin |
| `copy_hash_write` | Rust | 10 MiB | 19.26 ± 1.10 | 18.71 ± 0.12 | 2.8% | 21.0→17.0 | 154220→154483 | 0→1 | Descartado / manter Kotlin |
| `copy_hash_write` | Rust | 100 MiB | 198.27 ± 3.54 | 196.63 ± 3.81 | 0.8% | 193.0→195.0 | 205880→205843 | 0→1 | Descartado / manter Kotlin |
| `ed25519_sign` | Rust | 1 KiB | 1.98 ± 0.06 | 0.07 ± 0.01 | 96.3% | 3.0→0.0 | 138583→138583 | 0→1 | Migrado para Rust |
| `ed25519_sign` | Rust | 100 KiB | 2.97 ± 0.45 | 0.73 ± 0.02 | 75.6% | 5.0→4.0 | 146000→145963 | 0→1 | Migrado para Rust |
| `ed25519_sign` | Rust | 1 MiB | 21.41 ± 0.10 | 6.50 ± 0.03 | 69.6% | 21.0→5.0 | 148830→148957 | 0→1 | Migrado para Rust |
| `ed25519_sign` | Rust | 10 MiB | 283.65 ± 186.30 | 60.30 ± 3.47 | 78.7% | 230.0→62.0 | 248574→253065 | 0→1 | Migrado para Rust |
| `ed25519_verify` | Rust | 1 KiB | 2.77 ± 0.53 | 0.13 ± 0.03 | 95.2% | 5.0→0.0 | 133831→133682 | 0→1 | Migrado para Rust |
| `ed25519_verify` | Rust | 100 KiB | 2.15 ± 0.05 | 0.50 ± 0.05 | 76.8% | 2.0→0.0 | 135425→135332 | 0→1 | Migrado para Rust |
| `ed25519_verify` | Rust | 1 MiB | 11.34 ± 0.10 | 3.72 ± 0.10 | 67.1% | 17.0→1.0 | 147829→148293 | 0→1 | Migrado para Rust |
| `ed25519_verify` | Rust | 10 MiB | 109.53 ± 1.26 | 35.28 ± 0.48 | 67.8% | 111.0→33.0 | 204239→201433 | 0→1 | Migrado para Rust |
| `ffi_overhead` | Rust | — | 0.06 ± 0.09 | 0.62 ± 0.07 | -1021.5% | 0.0→1.0 | 194664→194662 | 0→20000 | Manter Kotlin; evitar chamadas minúsculas |
| `gzip_compress_random` | Rust | 1 KiB | 0.43 ± 0.02 | 0.33 ± 0.03 | 23.0% | 0.0→1.0 | 134230→134226 | 0→1 | Descartado (dados incompressíveis) |
| `gzip_compress_random` | Rust | 100 KiB | 4.13 ± 0.07 | 4.19 ± 0.05 | -1.5% | 4.0→6.0 | 136928→136968 | 0→1 | Descartado (dados incompressíveis) |
| `gzip_compress_random` | Rust | 1 MiB | 39.59 ± 0.60 | 43.53 ± 0.25 | -9.9% | 41.0→42.0 | 143399→143680 | 0→1 | Descartado (dados incompressíveis) |
| `gzip_compress_random` | Rust | 10 MiB | 388.58 ± 3.64 | 433.38 ± 7.22 | -11.5% | 387.0→432.0 | 206556→206488 | 0→1 | Descartado (dados incompressíveis) |
| `gzip_compress_random` | Rust | 100 MiB | 4256.36 ± 618.06 | 4770.92 ± 776.97 | -12.1% | 4102.0→4490.0 | 544409→545023 | 0→1 | Descartado (dados incompressíveis) |
| `gzip_compress_text` | Rust | 1 KiB | 0.40 ± 0.03 | 0.33 ± 0.07 | 17.6% | 0.0→0.0 | 132920→132916 | 0→1 | Rust no core; sem consumidor atual |
| `gzip_compress_text` | Rust | 100 KiB | 1.48 ± 0.34 | 1.05 ± 0.67 | 29.2% | 4.0→2.0 | 138593→138659 | 0→1 | Rust no core; sem consumidor atual |
| `gzip_compress_text` | Rust | 1 MiB | 8.45 ± 0.05 | 3.48 ± 0.05 | 58.8% | 8.0→3.0 | 140090→140124 | 0→1 | Rust no core; sem consumidor atual |
| `gzip_compress_text` | Rust | 10 MiB | 80.94 ± 0.25 | 29.89 ± 0.15 | 63.1% | 80.0→31.0 | 277975→277924 | 0→1 | Rust no core; sem consumidor atual |
| `gzip_compress_text` | Rust | 100 MiB | 797.54 ± 7.60 | 307.46 ± 45.88 | 61.4% | 791.0→292.0 | 541685→542100 | 0→1 | Rust no core; sem consumidor atual |
| `gzip_decompress_random` | Rust | 1 KiB | 0.21 ± 0.04 | 0.17 ± 0.02 | 20.9% | 0.0→1.0 | 137023→137016 | 0→1 | Rust no core; sem consumidor atual |
| `gzip_decompress_random` | Rust | 100 KiB | 0.67 ± 0.03 | 0.44 ± 0.03 | 34.2% | 1.0→0.0 | 143003→142936 | 0→1 | Rust no core; sem consumidor atual |
| `gzip_decompress_random` | Rust | 1 MiB | 4.19 ± 0.05 | 1.75 ± 0.06 | 58.3% | 1.0→3.0 | 149838→149872 | 0→1 | Rust no core; sem consumidor atual |
| `gzip_decompress_random` | Rust | 10 MiB | 36.69 ± 0.26 | 11.76 ± 0.31 | 68.0% | 39.0→13.0 | 213380→213308 | 0→1 | Rust no core; sem consumidor atual |
| `gzip_decompress_random` | Rust | 100 MiB | 392.50 ± 5.75 | 137.38 ± 9.83 | 65.0% | 387.0→135.0 | 550127→550724 | 0→1 | Rust no core; sem consumidor atual |
| `gzip_decompress_text` | Rust | 1 KiB | 0.22 ± 0.03 | 0.19 ± 0.04 | 12.1% | 1.0→0.0 | 135607→135610 | 0→1 | Rust no core; sem consumidor atual |
| `gzip_decompress_text` | Rust | 100 KiB | 0.45 ± 0.04 | 0.45 ± 0.02 | -0.7% | 1.0→1.0 | 139857→139801 | 0→1 | Rust no core; sem consumidor atual |
| `gzip_decompress_text` | Rust | 1 MiB | 1.66 ± 0.07 | 1.66 ± 0.07 | -0.0% | 4.0→1.0 | 146558→146489 | 0→1 | Rust no core; sem consumidor atual |
| `gzip_decompress_text` | Rust | 10 MiB | 13.43 ± 0.14 | 13.29 ± 0.49 | 1.0% | 14.0→15.0 | 209970→209887 | 0→1 | Rust no core; sem consumidor atual |
| `gzip_decompress_text` | Rust | 100 MiB | 143.00 ± 2.42 | 135.11 ± 1.46 | 5.5% | 140.0→135.0 | 546615→547442 | 0→1 | Rust no core; sem consumidor atual |
| `hash_ffi_256k_direct` | Rust | 1 KiB | 0.07 ± 0.01 | 0.05 ± 0.00 | 27.1% | 0.0→0.0 | 137938→137926 | 0→3 | Descartado / manter Kotlin |
| `hash_ffi_256k_direct` | Rust | 100 KiB | 0.26 ± 0.06 | 0.27 ± 0.06 | -1.1% | 0.0→0.0 | 150354→150495 | 0→3 | Descartado / manter Kotlin |
| `hash_ffi_256k_direct` | Rust | 1 MiB | 1.25 ± 0.05 | 1.42 ± 0.04 | -13.6% | 1.0→2.0 | 144794→144887 | 0→6 | Descartado / manter Kotlin |
| `hash_ffi_256k_direct` | Rust | 10 MiB | 11.87 ± 0.05 | 13.03 ± 0.07 | -9.8% | 11.0→12.0 | 143788→143883 | 0→42 | Descartado / manter Kotlin |
| `hash_ffi_256k_direct` | Rust | 100 MiB | 120.89 ± 0.41 | 132.60 ± 0.33 | -9.7% | 118.0→134.0 | 218228→218325 | 0→402 | Descartado / manter Kotlin |
| `hash_ffi_64k_array` | Rust | 1 KiB | 0.07 ± 0.03 | 0.13 ± 0.01 | -75.0% | 0.0→0.0 | 136604→136603 | 0→3 | Descartado / manter Kotlin |
| `hash_ffi_64k_array` | Rust | 100 KiB | 0.20 ± 0.01 | 0.35 ± 0.06 | -70.0% | 0.0→0.0 | 147695→147708 | 0→4 | Descartado / manter Kotlin |
| `hash_ffi_64k_array` | Rust | 1 MiB | 1.27 ± 0.04 | 2.32 ± 0.08 | -82.6% | 0.0→4.0 | 140302→140302 | 0→18 | Descartado / manter Kotlin |
| `hash_ffi_64k_array` | Rust | 10 MiB | 12.01 ± 0.08 | 22.45 ± 0.13 | -86.9% | 13.0→23.0 | 139282→139283 | 0→162 | Descartado / manter Kotlin |
| `hash_ffi_64k_array` | Rust | 100 MiB | 121.10 ± 3.15 | 232.11 ± 3.03 | -91.7% | 118.0→232.0 | 213694→213692 | 0→1602 | Descartado / manter Kotlin |
| `hpke_seal` | Rust | 1 KiB | 3.78 ± 0.07 | 0.16 ± 0.01 | 95.8% | 5.0→0.0 | 134212→134180 | 0→1 | Migrado para Rust |
| `hpke_seal` | Rust | 100 KiB | 3.72 ± 0.03 | 0.54 ± 0.04 | 85.4% | 3.0→1.0 | 142485→142321 | 0→1 | Migrado para Rust |
| `hpke_seal` | Rust | 1 MiB | 22.49 ± 1.96 | 3.71 ± 0.06 | 83.5% | 29.0→7.0 | 152851→152946 | 0→1 | Migrado para Rust |
| `hpke_seal` | Rust | 10 MiB | 204.60 ± 1.60 | 31.03 ± 0.46 | 84.8% | 213.0→32.0 | 228654→229108 | 0→1 | Migrado para Rust |
| `manifest_build` | Rust | 1 KiB | 0.08 ± 0.01 | 0.05 ± 0.00 | 40.0% | 1.0→0.0 | 134038→134037 | 0→1 | Descartado / manter Kotlin |
| `manifest_build` | Rust | 100 KiB | 0.32 ± 0.01 | 0.32 ± 0.01 | 1.5% | 1.0→0.0 | 142978→142942 | 0→1 | Descartado / manter Kotlin |
| `manifest_build` | Rust | 1 MiB | 2.14 ± 0.04 | 2.37 ± 0.05 | -10.6% | 3.0→2.0 | 135708→135672 | 0→1 | Descartado / manter Kotlin |
| `manifest_build` | Rust | 10 MiB | 20.88 ± 0.11 | 23.16 ± 0.13 | -10.9% | 20.0→24.0 | 134581→134546 | 0→1 | Descartado / manter Kotlin |
| `manifest_build` | Rust | 100 MiB | 223.25 ± 17.97 | 246.53 ± 24.80 | -10.4% | 216.0→236.0 | 208341→208296 | 0→1 | Descartado / manter Kotlin |
| `manifest_verify` | Rust | 1 KiB | 0.08 ± 0.01 | 0.05 ± 0.00 | 41.5% | 1.0→0.0 | 135308→135310 | 0→1 | Descartado / manter Kotlin |
| `manifest_verify` | Rust | 100 KiB | 0.31 ± 0.01 | 0.32 ± 0.01 | -1.2% | 0.0→1.0 | 145054→145024 | 0→1 | Descartado / manter Kotlin |
| `manifest_verify` | Rust | 1 MiB | 2.14 ± 0.04 | 2.38 ± 0.04 | -11.2% | 0.0→3.0 | 137715→137681 | 0→1 | Descartado / manter Kotlin |
| `manifest_verify` | Rust | 10 MiB | 20.86 ± 0.07 | 23.13 ± 0.05 | -10.9% | 20.0→24.0 | 136662→136628 | 0→1 | Descartado / manter Kotlin |
| `manifest_verify` | Rust | 100 MiB | 213.04 ± 1.74 | 237.25 ± 2.53 | -11.4% | 210.0→234.0 | 210926→210876 | 0→1 | Descartado / manter Kotlin |
| `sha256` | Rust | 1 KiB | 0.11 ± 0.04 | 0.27 ± 0.63 | -133.9% | 1.0→0.0 | 130620→130528 | 0→1 | Descartado / manter Kotlin |
| `sha256` | Rust | 100 KiB | 0.22 ± 0.03 | 0.22 ± 0.03 | -0.2% | 0.0→1.0 | 136590→136512 | 0→1 | Descartado / manter Kotlin |
| `sha256` | Rust | 1 MiB | 1.23 ± 0.06 | 1.34 ± 0.04 | -8.6% | 2.0→1.0 | 146928→146895 | 0→1 | Descartado / manter Kotlin |
| `sha256` | Rust | 10 MiB | 11.83 ± 0.06 | 12.90 ± 0.06 | -9.0% | 14.0→13.0 | 150430→150395 | 0→1 | Descartado / manter Kotlin |
| `sha256` | Rust | 100 MiB | 121.73 ± 1.57 | 131.70 ± 1.03 | -8.2% | 120.0→130.0 | 201768→201732 | 0→1 | Descartado / manter Kotlin |
| `upload_memory` | Rust | 1 KiB | 0.26 ± 0.03 | 0.27 ± 0.01 | -5.6% | 0.0→2.0 | 133386→133388 | 0→3 | Descartado / manter Kotlin |
| `upload_memory` | Rust | 100 KiB | 0.93 ± 0.49 | 0.88 ± 0.22 | 4.7% | 0.0→1.0 | 136046→136191 | 0→3 | Descartado / manter Kotlin |
| `upload_memory` | Rust | 1 MiB | 3.47 ± 0.28 | 2.85 ± 1.33 | 17.8% | 3.0→6.0 | 146631→146115 | 0→6 | Descartado / manter Kotlin |
| `upload_memory` | Rust | 10 MiB | 29.30 ± 1.29 | 19.02 ± 0.25 | 35.1% | 33.0→22.0 | 179213→174101 | 0→42 | Descartado / manter Kotlin |
| `upload_memory` | Rust | 100 MiB | 290.49 ± 6.75 | 195.22 ± 0.75 | 32.8% | 347.0→192.0 | 436040→334350 | 0→402 | Descartado / manter Kotlin |
| `verify` | Rust | 1 KiB | 0.08 ± 0.01 | 0.06 ± 0.01 | 28.8% | 0.0→1.0 | 131493→131492 | 0→1 | Descartado / manter Kotlin |
| `verify` | Rust | 100 KiB | 0.22 ± 0.03 | 0.21 ± 0.02 | 3.0% | 0.0→1.0 | 138335→138303 | 0→1 | Descartado / manter Kotlin |
| `verify` | Rust | 1 MiB | 1.24 ± 0.04 | 1.35 ± 0.05 | -9.3% | 2.0→1.0 | 148937→148903 | 0→1 | Descartado / manter Kotlin |
| `verify` | Rust | 10 MiB | 11.83 ± 0.05 | 12.92 ± 0.11 | -9.2% | 14.0→12.0 | 152423→152392 | 0→1 | Descartado / manter Kotlin |
| `verify` | Rust | 100 MiB | 122.41 ± 1.82 | 132.59 ± 1.45 | -8.3% | 123.0→129.0 | 203807→203776 | 0→1 | Descartado / manter Kotlin |

### Execuções individuais no dispositivo físico (10 antes / 10 depois, ms)

| Cenário | Tam. | Antes (ms) | Depois (ms) |
|---|---|---|---|
| `aes_open` | 1 KiB | 0.502, 0.540, 0.514, 0.532, 0.544, 0.802, 0.701, 0.670, 0.651, 0.654 | 0.014, 0.011, 0.017, 0.013, 0.016, 0.011, 0.039, 0.015, 0.018, 0.014 |
| `aes_open` | 100 KiB | 5.085, 3.137, 3.078, 3.067, 3.060, 3.048, 2.955, 2.045, 2.082, 2.114 | 0.285, 0.286, 0.316, 0.295, 0.296, 0.333, 0.307, 0.337, 0.316, 0.278 |
| `aes_open` | 1 MiB | 20.549, 20.638, 21.184, 25.253, 23.669, 20.490, 20.931, 21.168, 20.854, 25.363 | 2.792, 2.830, 2.961, 2.899, 2.994, 2.779, 2.832, 2.869, 3.053, 3.212 |
| `aes_open` | 10 MiB | 211.031, 212.992, 205.408, 206.435, 211.028, 214.856, 207.175, 210.777, 211.673, 207.030 | 25.657, 27.240, 25.620, 23.950, 25.113, 23.631, 25.969, 25.767, 26.032, 26.141 |
| `aes_open` | 100 MiB | 2065.540, 2041.471, 2062.348, 2367.555, 2043.328, 2068.917, 2076.534, 2075.102, 2093.295, 2534.842 | 232.124, 237.456, 235.867, 244.244, 233.690, 241.473, 234.591, 249.790, 235.564, 251.701 |
| `aes_seal` | 1 KiB | 0.674, 0.662, 0.670, 0.696, 0.592, 0.510, 0.502, 0.517, 0.508, 0.589 | 0.025, 0.007, 0.011, 0.007, 0.015, 0.008, 0.011, 0.007, 0.011, 0.007 |
| `aes_seal` | 100 KiB | 4.117, 4.166, 4.189, 3.899, 3.805, 3.870, 3.721, 2.047, 2.032, 2.052 | 0.296, 0.327, 0.327, 0.308, 0.371, 0.307, 0.330, 0.285, 0.308, 0.296 |
| `aes_seal` | 1 MiB | 24.353, 19.493, 19.678, 19.952, 19.767, 26.410, 20.476, 20.000, 20.046, 20.840 | 3.081, 2.624, 2.955, 2.807, 2.896, 2.810, 2.809, 2.800, 2.694, 2.797 |
| `aes_seal` | 10 MiB | 205.674, 196.663, 194.427, 197.472, 208.688, 204.422, 195.491, 199.949, 198.710, 197.356 | 25.453, 24.483, 27.384, 26.935, 25.458, 24.398, 25.056, 24.364, 25.442, 24.169 |
| `aes_seal` | 100 MiB | 1981.158, 1986.350, 2012.686, 2011.326, 2018.576, 2005.145, 2019.236, 1990.566, 2224.403, 2027.107 | 232.981, 238.053, 241.660, 243.177, 234.648, 250.088, 233.243, 254.748, 250.636, 244.270 |
| `argon2id` | — | 630.043, 647.469, 640.270, 662.441, 667.530, 644.355, 634.558, 628.551, 646.434, 639.670 | 197.730, 201.746, 198.603, 202.333, 201.738, 205.792, 200.556, 205.138, 203.915, 205.259 |
| `blob_store_direct` | 1 KiB | 0.424, 0.423, 0.392, 0.372, 0.352, 0.323, 0.458, 2.738, 0.550, 0.520 | 0.562, 5.143, 0.649, 0.683, 0.623, 0.558, 0.769, 0.709, 0.782, 0.701 |
| `blob_store_direct` | 100 KiB | 0.829, 0.761, 0.713, 0.779, 0.590, 0.633, 0.727, 0.574, 0.526, 0.598 | 1.555, 1.125, 1.084, 1.033, 0.884, 0.878, 0.863, 0.832, 0.806, 0.951 |
| `blob_store_direct` | 1 MiB | 2.515, 2.373, 2.412, 2.649, 2.416, 2.743, 2.294, 2.658, 2.426, 2.317 | 3.262, 3.435, 3.275, 3.342, 6.929, 8.993, 4.109, 4.047, 3.338, 3.074 |
| `blob_store_direct` | 10 MiB | 20.378, 20.581, 20.359, 20.430, 20.299, 20.670, 20.425, 20.562, 20.217, 20.610 | 28.103, 28.252, 28.413, 28.562, 28.409, 28.239, 28.220, 28.118, 27.893, 27.005 |
| `blob_store_direct` | 100 MiB | 234.278, 213.195, 212.263, 213.160, 211.167, 212.632, 211.727, 211.650, 211.397, 211.794 | 270.034, 276.092, 293.540, 295.506, 292.565, 291.031, 294.304, 292.213, 296.673, 291.722 |
| `blob_store_stream` | 1 KiB | 0.374, 0.448, 0.365, 0.395, 0.382, 0.345, 0.327, 0.324, 0.311, 0.319 | 0.356, 0.429, 0.368, 0.412, 0.369, 0.357, 0.333, 0.309, 0.313, 0.318 |
| `blob_store_stream` | 100 KiB | 0.544, 0.547, 0.523, 0.555, 0.607, 0.758, 0.634, 0.581, 0.555, 0.616 | 0.669, 0.602, 0.612, 0.579, 0.597, 0.567, 0.696, 0.677, 0.666, 0.581 |
| `blob_store_stream` | 1 MiB | 2.470, 2.272, 2.217, 2.442, 2.355, 2.329, 2.396, 2.298, 2.247, 2.441 | 2.367, 2.326, 2.391, 2.414, 2.291, 2.262, 2.383, 2.348, 2.408, 2.319 |
| `blob_store_stream` | 10 MiB | 20.657, 20.245, 20.263, 20.431, 20.420, 20.213, 20.190, 20.438, 19.883, 20.316 | 21.278, 24.105, 19.113, 18.900, 18.972, 18.981, 18.981, 18.944, 18.971, 19.135 |
| `blob_store_stream` | 100 MiB | 209.666, 210.998, 214.554, 211.039, 209.542, 212.622, 210.901, 211.029, 207.973, 209.977 | 195.280, 196.778, 198.315, 195.735, 196.844, 195.034, 197.358, 194.672, 194.354, 195.890 |
| `copy_hash_write` | 1 KiB | 0.180, 0.191, 0.172, 0.187, 0.165, 0.179, 0.168, 0.168, 0.199, 0.169 | 0.141, 0.140, 0.147, 0.152, 0.130, 0.125, 0.141, 0.125, 0.144, 0.137 |
| `copy_hash_write` | 100 KiB | 0.415, 0.422, 0.376, 0.425, 0.414, 0.429, 0.386, 0.419, 0.519, 0.419 | 0.452, 0.448, 0.477, 0.440, 0.468, 0.441, 0.455, 0.414, 0.449, 0.441 |
| `copy_hash_write` | 1 MiB | 2.102, 2.032, 2.160, 2.339, 2.047, 2.179, 2.130, 2.164, 2.011, 2.083 | 2.100, 2.092, 2.249, 2.182, 2.247, 3.062, 2.111, 2.140, 2.125, 2.172 |
| `copy_hash_write` | 10 MiB | 18.665, 18.756, 18.902, 19.266, 18.992, 18.822, 18.843, 19.006, 18.959, 22.353 | 18.791, 18.629, 18.931, 18.613, 18.612, 18.671, 18.711, 18.596, 18.865, 18.709 |
| `copy_hash_write` | 100 MiB | 205.487, 200.401, 203.001, 195.224, 195.748, 196.917, 195.549, 197.766, 196.742, 195.818 | 198.757, 197.936, 205.101, 198.946, 196.875, 194.461, 194.857, 192.577, 194.337, 192.430 |
| `ed25519_sign` | 1 KiB | 1.990, 2.067, 1.983, 2.003, 2.018, 2.053, 1.902, 1.898, 1.967, 1.909 | 0.070, 0.067, 0.072, 0.067, 0.073, 0.071, 0.086, 0.070, 0.076, 0.072 |
| `ed25519_sign` | 100 KiB | 3.560, 3.579, 3.331, 2.672, 2.588, 2.600, 2.729, 2.511, 3.479, 2.645 | 0.720, 0.704, 0.723, 0.705, 0.720, 0.725, 0.726, 0.740, 0.750, 0.742 |
| `ed25519_sign` | 1 MiB | 21.290, 21.401, 21.473, 21.423, 21.593, 21.411, 21.250, 21.481, 21.308, 21.431 | 6.522, 6.531, 6.514, 6.485, 6.476, 6.532, 6.442, 6.482, 6.549, 6.474 |
| `ed25519_sign` | 10 MiB | 207.798, 212.085, 212.519, 236.066, 808.116, 274.528, 271.049, 193.621, 211.146, 209.544 | 62.958, 62.819, 62.453, 63.094, 55.637, 58.799, 54.726, 56.630, 62.617, 63.282 |
| `ed25519_verify` | 1 KiB | 4.075, 3.017, 2.956, 2.710, 2.692, 2.664, 2.731, 2.287, 2.289, 2.292 | 0.166, 0.138, 0.141, 0.130, 0.196, 0.117, 0.112, 0.102, 0.105, 0.136 |
| `ed25519_verify` | 100 KiB | 2.120, 2.231, 2.142, 2.230, 2.105, 2.180, 2.095, 2.135, 2.112, 2.157 | 0.457, 0.470, 0.511, 0.449, 0.461, 0.504, 0.632, 0.505, 0.508, 0.486 |
| `ed25519_verify` | 1 MiB | 11.249, 11.252, 11.423, 11.461, 11.465, 11.281, 11.318, 11.236, 11.261, 11.432 | 3.787, 3.598, 3.771, 3.709, 3.682, 3.716, 3.956, 3.640, 3.748, 3.638 |
| `ed25519_verify` | 10 MiB | 110.614, 110.184, 111.499, 110.290, 110.276, 109.676, 108.734, 107.928, 108.036, 108.065 | 36.002, 35.475, 35.136, 35.138, 34.943, 35.502, 36.067, 35.030, 34.756, 34.712 |
| `ffi_overhead` | — | 0.201, 0.173, 0.175, 0.000, 0.000, 0.001, 0.001, 0.001, 0.000, 0.001 | 0.736, 0.768, 0.580, 0.572, 0.589, 0.590, 0.621, 0.578, 0.563, 0.597 |
| `gzip_compress_random` | 1 KiB | 0.409, 0.438, 0.413, 0.437, 0.393, 0.442, 0.403, 0.449, 0.430, 0.439 | 0.395, 0.315, 0.359, 0.313, 0.304, 0.324, 0.301, 0.309, 0.325, 0.330 |
| `gzip_compress_random` | 100 KiB | 4.129, 4.079, 4.081, 4.237, 4.096, 4.114, 4.083, 4.228, 4.042, 4.202 | 4.200, 4.199, 4.183, 4.123, 4.281, 4.149, 4.175, 4.203, 4.242, 4.140 |
| `gzip_compress_random` | 1 MiB | 39.147, 39.838, 39.309, 38.980, 39.956, 40.937, 39.154, 39.233, 40.052, 39.312 | 43.393, 43.330, 43.433, 43.474, 43.469, 43.645, 44.088, 43.784, 43.394, 43.283 |
| `gzip_compress_random` | 10 MiB | 385.816, 392.148, 384.741, 389.054, 396.519, 390.633, 386.584, 385.376, 387.400, 387.555 | 429.483, 428.017, 438.079, 430.015, 441.594, 430.382, 449.368, 428.923, 428.167, 429.793 |
| `gzip_compress_random` | 100 MiB | 3965.166, 4048.285, 3986.882, 4017.220, 4043.478, 6002.432, 4229.482, 4124.013, 4054.148, 4092.469 | 4463.977, 4478.463, 4372.889, 4409.464, 5166.375, 6884.842, 4455.077, 4561.361, 4449.227, 4467.508 |
| `gzip_compress_text` | 1 KiB | 0.421, 0.467, 0.383, 0.417, 0.382, 0.365, 0.399, 0.391, 0.364, 0.389 | 0.450, 0.330, 0.299, 0.286, 0.431, 0.279, 0.279, 0.266, 0.385, 0.275 |
| `gzip_compress_text` | 100 KiB | 2.405, 1.426, 1.443, 1.563, 1.466, 1.335, 1.289, 1.310, 1.368, 1.175 | 0.818, 0.789, 2.944, 1.091, 0.895, 0.833, 0.779, 0.759, 0.729, 0.827 |
| `gzip_compress_text` | 1 MiB | 8.456, 8.417, 8.374, 8.470, 8.515, 8.509, 8.396, 8.494, 8.419, 8.441 | 3.485, 3.521, 3.512, 3.466, 3.464, 3.541, 3.385, 3.543, 3.487, 3.417 |
| `gzip_compress_text` | 10 MiB | 81.514, 80.879, 80.843, 80.740, 80.685, 81.196, 80.719, 80.916, 80.905, 81.014 | 30.149, 29.817, 29.928, 30.002, 29.739, 29.801, 29.770, 29.822, 30.106, 29.787 |
| `gzip_compress_text` | 100 MiB | 793.932, 797.297, 792.634, 793.636, 793.178, 798.083, 794.402, 791.113, 815.910, 805.255 | 287.947, 288.519, 286.145, 287.726, 287.289, 289.530, 288.636, 287.367, 428.282, 343.204 |
| `gzip_decompress_random` | 1 KiB | 0.180, 0.217, 0.193, 0.222, 0.203, 0.314, 0.200, 0.199, 0.188, 0.222 | 0.205, 0.156, 0.169, 0.158, 0.159, 0.161, 0.167, 0.153, 0.178, 0.185 |
| `gzip_decompress_random` | 100 KiB | 0.640, 0.672, 0.627, 0.684, 0.675, 0.669, 0.649, 0.731, 0.642, 0.694 | 0.412, 0.415, 0.485, 0.464, 0.433, 0.418, 0.437, 0.411, 0.431, 0.495 |
| `gzip_decompress_random` | 1 MiB | 4.276, 4.220, 4.188, 4.200, 4.128, 4.182, 4.148, 4.194, 4.129, 4.216 | 1.721, 1.774, 1.677, 1.820, 1.673, 1.807, 1.677, 1.814, 1.726, 1.778 |
| `gzip_decompress_random` | 10 MiB | 37.192, 36.558, 36.573, 36.869, 36.344, 36.846, 36.735, 36.408, 36.543, 36.845 | 11.659, 11.497, 11.709, 12.043, 12.537, 11.699, 11.530, 11.607, 11.646, 11.662 |
| `gzip_decompress_random` | 100 MiB | 393.290, 404.845, 392.336, 392.555, 387.424, 390.974, 385.756, 399.161, 387.469, 391.209 | 151.280, 159.312, 131.377, 129.828, 135.080, 130.232, 134.122, 135.998, 133.520, 133.078 |
| `gzip_decompress_text` | 1 KiB | 0.195, 0.203, 0.247, 0.216, 0.186, 0.229, 0.203, 0.231, 0.197, 0.277 | 0.191, 0.162, 0.189, 0.199, 0.179, 0.165, 0.184, 0.301, 0.180, 0.170 |
| `gzip_decompress_text` | 100 KiB | 0.415, 0.423, 0.465, 0.427, 0.492, 0.441, 0.420, 0.427, 0.421, 0.551 | 0.477, 0.414, 0.469, 0.437, 0.464, 0.437, 0.474, 0.444, 0.459, 0.438 |
| `gzip_decompress_text` | 1 MiB | 1.774, 1.718, 1.655, 1.602, 1.683, 1.744, 1.575, 1.626, 1.595, 1.657 | 1.673, 1.698, 1.668, 1.683, 1.580, 1.608, 1.622, 1.721, 1.790, 1.588 |
| `gzip_decompress_text` | 10 MiB | 13.423, 13.584, 13.226, 13.416, 13.280, 13.411, 13.485, 13.687, 13.346, 13.398 | 13.864, 12.783, 13.879, 12.846, 13.372, 12.889, 14.055, 13.288, 13.018, 12.881 |
| `gzip_decompress_text` | 100 MiB | 139.834, 144.930, 143.897, 143.473, 139.181, 144.626, 141.416, 142.992, 142.427, 147.207 | 132.707, 134.284, 134.115, 138.114, 134.586, 134.750, 136.000, 134.713, 136.043, 135.818 |
| `hash_ffi_256k_direct` | 1 KiB | 0.055, 0.071, 0.062, 0.068, 0.065, 0.061, 0.103, 0.063, 0.057, 0.075 | 0.045, 0.051, 0.050, 0.046, 0.051, 0.044, 0.052, 0.053, 0.055, 0.047 |
| `hash_ffi_256k_direct` | 100 KiB | 0.252, 0.257, 0.215, 0.233, 0.217, 0.226, 0.218, 0.420, 0.317, 0.290 | 0.231, 0.227, 0.236, 0.215, 0.269, 0.241, 0.206, 0.411, 0.320, 0.318 |
| `hash_ffi_256k_direct` | 1 MiB | 1.196, 1.264, 1.214, 1.323, 1.226, 1.303, 1.211, 1.303, 1.205, 1.226 | 1.492, 1.385, 1.458, 1.384, 1.429, 1.388, 1.457, 1.385, 1.381, 1.404 |
| `hash_ffi_256k_direct` | 10 MiB | 11.817, 11.834, 11.861, 11.970, 11.839, 11.931, 11.843, 11.830, 11.908, 11.908 | 12.990, 13.095, 13.128, 13.023, 13.020, 13.008, 13.075, 13.003, 12.894, 13.103 |
| `hash_ffi_256k_direct` | 100 MiB | 121.004, 121.116, 121.171, 121.112, 121.707, 120.622, 120.297, 120.714, 120.520, 120.626 | 132.700, 132.232, 132.604, 132.938, 132.843, 132.460, 132.229, 132.567, 132.218, 133.198 |
| `hash_ffi_64k_array` | 1 KiB | 0.069, 0.061, 0.058, 0.066, 0.060, 0.060, 0.106, 0.063, 0.058, 0.137 | 0.124, 0.129, 0.132, 0.132, 0.128, 0.131, 0.131, 0.142, 0.116, 0.127 |
| `hash_ffi_64k_array` | 100 KiB | 0.213, 0.207, 0.191, 0.206, 0.201, 0.212, 0.197, 0.196, 0.202, 0.211 | 0.312, 0.300, 0.469, 0.321, 0.312, 0.446, 0.318, 0.294, 0.356, 0.331 |
| `hash_ffi_64k_array` | 1 MiB | 1.231, 1.244, 1.301, 1.310, 1.233, 1.265, 1.218, 1.237, 1.301, 1.340 | 2.341, 2.391, 2.268, 2.433, 2.326, 2.182, 2.351, 2.317, 2.344, 2.198 |
| `hash_ffi_64k_array` | 10 MiB | 12.132, 12.045, 11.954, 12.064, 12.023, 12.045, 11.860, 12.028, 11.914, 12.045 | 22.198, 22.543, 22.341, 22.452, 22.520, 22.323, 22.425, 22.531, 22.551, 22.603 |
| `hash_ffi_64k_array` | 100 MiB | 119.787, 119.552, 120.895, 120.256, 129.953, 120.215, 120.037, 119.299, 120.611, 120.399 | 228.453, 228.108, 232.468, 227.738, 233.088, 235.975, 233.895, 234.038, 235.470, 231.821 |
| `hpke_seal` | 1 KiB | 3.750, 3.825, 3.818, 3.834, 3.874, 3.797, 3.841, 3.662, 3.666, 3.772 | 0.155, 0.165, 0.159, 0.165, 0.157, 0.148, 0.160, 0.148, 0.172, 0.174 |
| `hpke_seal` | 100 KiB | 3.722, 3.769, 3.748, 3.708, 3.725, 3.704, 3.692, 3.732, 3.722, 3.679 | 0.523, 0.525, 0.559, 0.530, 0.635, 0.500, 0.553, 0.523, 0.560, 0.521 |
| `hpke_seal` | 1 MiB | 21.410, 21.525, 21.071, 26.911, 21.740, 21.333, 21.228, 24.628, 23.742, 21.335 | 3.737, 3.644, 3.699, 3.708, 3.701, 3.641, 3.827, 3.773, 3.656, 3.693 |
| `hpke_seal` | 10 MiB | 206.766, 206.788, 204.173, 204.512, 202.430, 205.754, 203.198, 202.375, 205.032, 205.016 | 31.744, 30.643, 31.281, 30.611, 31.336, 30.472, 31.695, 30.906, 30.817, 30.791 |
| `manifest_build` | 1 KiB | 0.079, 0.097, 0.080, 0.090, 0.079, 0.086, 0.077, 0.087, 0.079, 0.085 | 0.054, 0.047, 0.053, 0.047, 0.052, 0.048, 0.049, 0.054, 0.056, 0.043 |
| `manifest_build` | 100 KiB | 0.309, 0.321, 0.305, 0.311, 0.314, 0.319, 0.334, 0.321, 0.351, 0.322 | 0.314, 0.323, 0.303, 0.315, 0.310, 0.317, 0.313, 0.333, 0.324, 0.306 |
| `manifest_build` | 1 MiB | 2.114, 2.097, 2.213, 2.165, 2.157, 2.138, 2.099, 2.205, 2.102, 2.120 | 2.417, 2.312, 2.405, 2.304, 2.322, 2.337, 2.340, 2.417, 2.383, 2.434 |
| `manifest_build` | 10 MiB | 20.874, 20.882, 20.897, 20.812, 20.789, 20.882, 20.809, 20.816, 20.873, 21.181 | 23.121, 23.162, 23.076, 23.059, 23.301, 23.150, 23.044, 22.997, 23.262, 23.404 |
| `manifest_build` | 100 MiB | 216.811, 216.704, 209.969, 213.378, 270.154, 231.400, 214.562, 216.238, 230.308, 212.955 | 237.405, 239.831, 233.627, 316.648, 241.580, 242.482, 240.478, 240.535, 237.640, 235.039 |
| `manifest_verify` | 1 KiB | 0.083, 0.095, 0.083, 0.087, 0.079, 0.079, 0.075, 0.089, 0.086, 0.078 | 0.055, 0.049, 0.052, 0.045, 0.050, 0.046, 0.047, 0.048, 0.050, 0.047 |
| `manifest_verify` | 100 KiB | 0.307, 0.312, 0.310, 0.309, 0.330, 0.320, 0.298, 0.309, 0.306, 0.315 | 0.297, 0.329, 0.316, 0.315, 0.319, 0.323, 0.309, 0.296, 0.312, 0.335 |
| `manifest_verify` | 1 MiB | 2.105, 2.098, 2.112, 2.108, 2.145, 2.109, 2.189, 2.197, 2.174, 2.163 | 2.405, 2.356, 2.432, 2.428, 2.392, 2.335, 2.365, 2.347, 2.332, 2.416 |
| `manifest_verify` | 10 MiB | 20.807, 20.940, 20.793, 20.839, 20.852, 20.813, 20.798, 20.865, 20.880, 21.001 | 23.177, 23.172, 23.086, 23.134, 23.020, 23.160, 23.157, 23.111, 23.142, 23.102 |
| `manifest_verify` | 100 MiB | 213.821, 212.557, 213.166, 211.841, 212.363, 212.763, 213.162, 212.618, 210.743, 217.387 | 236.685, 236.684, 236.822, 236.816, 236.286, 235.931, 241.913, 241.540, 233.773, 236.005 |
| `sha256` | 1 KiB | 0.158, 0.100, 0.144, 0.201, 0.098, 0.114, 0.082, 0.082, 0.078, 0.085 | 0.082, 0.060, 2.058, 0.080, 0.059, 0.072, 0.066, 0.073, 0.069, 0.051 |
| `sha256` | 100 KiB | 0.199, 0.219, 0.195, 0.211, 0.195, 0.230, 0.209, 0.213, 0.286, 0.206 | 0.225, 0.206, 0.300, 0.209, 0.216, 0.201, 0.204, 0.199, 0.214, 0.194 |
| `sha256` | 1 MiB | 1.211, 1.323, 1.201, 1.316, 1.187, 1.198, 1.199, 1.193, 1.306, 1.203 | 1.381, 1.318, 1.403, 1.314, 1.334, 1.295, 1.307, 1.388, 1.307, 1.347 |
| `sha256` | 10 MiB | 11.758, 11.807, 11.832, 11.851, 11.815, 11.902, 11.867, 11.874, 11.738, 11.899 | 12.919, 12.902, 12.868, 12.895, 13.002, 12.906, 12.901, 12.790, 12.965, 12.825 |
| `sha256` | 100 MiB | 119.910, 120.300, 120.149, 119.933, 122.127, 124.492, 122.605, 123.050, 122.258, 122.513 | 131.747, 130.295, 130.594, 131.182, 131.311, 131.556, 133.455, 133.240, 131.327, 132.246 |
| `upload_memory` | 1 KiB | 0.236, 0.255, 0.246, 0.345, 0.262, 0.234, 0.246, 0.246, 0.245, 0.237 | 0.273, 0.267, 0.276, 0.264, 0.281, 0.255, 0.272, 0.258, 0.294, 0.256 |
| `upload_memory` | 100 KiB | 0.692, 0.948, 2.276, 0.811, 1.025, 0.730, 0.786, 0.717, 0.675, 0.596 | 0.759, 0.667, 1.186, 1.326, 0.927, 0.884, 0.761, 0.728, 0.857, 0.726 |
| `upload_memory` | 1 MiB | 3.199, 3.331, 3.353, 3.316, 3.519, 3.748, 4.150, 3.367, 3.417, 3.295 | 2.311, 2.249, 2.326, 2.404, 2.295, 6.496, 3.428, 2.429, 2.353, 2.221 |
| `upload_memory` | 10 MiB | 28.355, 29.545, 29.075, 32.285, 28.898, 28.384, 30.543, 28.748, 27.810, 29.344 | 19.025, 18.936, 18.958, 19.492, 18.817, 18.945, 19.304, 19.210, 18.649, 18.909 |
| `upload_memory` | 100 MiB | 298.841, 285.596, 293.445, 281.557, 295.882, 281.847, 290.242, 287.427, 289.005, 301.085 | 194.261, 194.007, 194.539, 195.185, 195.658, 196.306, 195.914, 195.755, 195.218, 195.321 |
| `verify` | 1 KiB | 0.077, 0.089, 0.081, 0.095, 0.080, 0.080, 0.085, 0.077, 0.080, 0.078 | 0.061, 0.052, 0.069, 0.059, 0.071, 0.051, 0.056, 0.050, 0.064, 0.053 |
| `verify` | 100 KiB | 0.207, 0.225, 0.193, 0.221, 0.198, 0.219, 0.195, 0.220, 0.288, 0.222 | 0.220, 0.191, 0.226, 0.193, 0.220, 0.197, 0.249, 0.194, 0.228, 0.202 |
| `verify` | 1 MiB | 1.315, 1.202, 1.223, 1.205, 1.189, 1.262, 1.241, 1.303, 1.208, 1.205 | 1.305, 1.340, 1.316, 1.302, 1.413, 1.305, 1.446, 1.344, 1.408, 1.323 |
| `verify` | 10 MiB | 11.739, 11.831, 11.854, 11.894, 11.768, 11.822, 11.846, 11.902, 11.780, 11.862 | 13.026, 12.943, 12.825, 12.866, 12.991, 12.857, 13.132, 12.896, 12.727, 12.961 |
| `verify` | 100 MiB | 119.611, 123.316, 122.851, 119.706, 121.302, 124.445, 122.760, 122.464, 122.333, 125.292 | 130.967, 131.948, 133.524, 131.641, 132.895, 130.455, 133.534, 133.207, 132.333, 135.439 |
