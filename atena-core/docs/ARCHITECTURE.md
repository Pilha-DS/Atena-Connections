# Arquitetura do Atena Core

## Objetivo

O Atena Core concentra a infraestrutura operacional compartilhada entre
Embedded, Sync e Hub. Ele não depende de interface gráfica, sistema
operacional, framework de aplicação nem regras de negócio dos aplicativos.

O SDK continua sendo a porta de entrada dos desenvolvedores. O Core é uma
biblioteca consumida pelo SDK e, no futuro, por componentes de Sync e Hub que
precisem das mesmas regras.

## Limites das quatro peças

| Peça | Responsabilidade | O que não pertence a ela |
| --- | --- | --- |
| Atena Core | Protocolo, transferência, blocos, segurança, replicação, consistência, conflitos, storage, transporte e runtime compartilhados | UI, APIs nativas de plataforma, regras de negócio dos apps |
| Atena SDK | Fachada pública `AtenaSync`, configuração, bindings, integração de plataforma e acesso ao Core | Algoritmos duplicados de sincronização |
| Atena Embedded | Execução do Core no ciclo de vida do app | Daemon permanente, serviço obrigatório |
| Atena Sync | Processo compartilhado e permanente que centraliza a sincronização | Duplicar o motor que já vive no Core/SDK |
| Atena Hub | Infraestrutura remota, contas, armazenamento e retransmissão | Descriptografar conteúdo protegido ou possuir chaves privadas de conteúdo |

```mermaid
flowchart TD
    Apps[Aplicativos] --> SDK[Atena SDK]
    SDK --> Embedded[Atena Embedded]
    SDK --> Sync[Atena Sync]
    SDK --> Hub[Atena Hub]
    Embedded --> Core[Atena Core - Rust]
    Sync --> Core
    Hub --> Core
```

## Estrutura do workspace

O workspace fica em `atena-core/` na raiz do monorepo e tem build próprio. A
estrutura inicial contém apenas crates com responsabilidade concreta:

| Crate | Estado | Responsabilidade |
| --- | --- | --- |
| `crates/atena-transfer` | Implementado nesta fase | Hash SHA-256 incremental/streaming, verificação de integridade e manifesto de blocos versionado |
| `crates/atena-core` | Implementado nesta fase | Fachada UniFFI e exportação segura das operações do Core |
| `crates/atena-uniffi-bindgen` | Implementado nesta fase | Geração dos bindings Kotlin sem depender de binário global |
| `crates/atena-protocol` | Implementado nesta fase | Contratos, modelos, identificadores, validação e versionamento |
| `crates/atena-security` | Implementado (primitivas) | Ed25519, X25519/HPKE, HKDF-SHA256, AES-256-GCM, Argon2id, JSON canônico e validação de envelope v2 |
| `crates/atena-storage` | Fase 6 | Metadados, blobs, filas e persistência compartilhada |
| `crates/atena-transport` | Fase 6 | Seleção, fallback, cooldown e sessões de transporte |
| `crates/atena-runtime` | Fase 6 | Estados, eventos, workers, limites e liberação de recursos |
| `crates/atena-replication` | Fase 5 | Replicação entre métodos e transportes |
| `crates/atena-consistency` | Implementado (regra base) | Regra determinística `streamWins` para convergência de streams; recolhedores, confirmações, idempotência e tombstones seguem em Kotlin |
| `crates/atena-conflict` | Fase 5 | Níveis de resolução de conflitos e convergência |

Crates das fases futuras são criadas somente quando houver responsabilidade
implementada e testável. Evitar crate vazio, dependência circular e abstração
sem chamador.

## Features Cargo

As features `embedded`, `sync` e `hub` serão declaradas quando existirem
módulos opcionais reais para separar. Nesta fase o Core contém apenas hash e
não há ganho em criar features vazias.

## Separação de plataforma

Permanecem em Kotlin:

- Jetpack Compose, Compose Desktop, dashboard e configurações visuais;
- Android Foreground Service, WorkManager e permissões;
- Android Keystore, NSD, Wi-Fi, AP privado, Bluetooth e clipboard;
- captura/exibição de notificações, widgets e integrações específicas do SO;
- fachada pública do SDK Kotlin.

O Core decide regras e processamento; a plataforma fornece fatos e executa
acessos nativos quando necessário.

## Princípios de implementação

- Local-first, offline-first e Hub opcional.
- Inicialização sob demanda e processamento orientado a eventos.
- Limites de memória definidos por buffers e concorrência, não pelo tamanho do
  arquivo.
- Nenhum arquivo completo atravessa a fronteira FFI.
- Sem polling desnecessário e sem runtime redundante.
- Sem `unsafe` sem justificativa documentada.
- Formatos persistidos e contratos existentes preservados até haver migração
  validada.

## Estado atual da fundação

Na Fase 1, a primeira operação compartilhada passou a ser o hash SHA-256. O SDK
usa o hasher incremental Rust em `FileBlobStore.put`, mantendo o mesmo formato
hexadecimal minúsculo de 64 caracteres.

Na Fase 2, o `atena-protocol` centraliza a validação de `app_id`, `atena_id`,
`contract` e `blobName`, consumida pelo SDK e, por delegação, pelo Sync. O
`atena-transfer` ganhou o manifesto de blocos versionado
(`atena-block-manifest-v1`, blocos candidatos de 256 KiB a 8 MiB, padrão 1 MiB
medido em `docs/BENCHMARKS.md`). Rotas de blob do SDK e do Sync passaram a
gravar e ler em streaming com buffer fixo de 64 KiB, sem carregar o arquivo
completo em `ByteArray`; o layout em disco e os contratos JSON/Ktor foram
preservados. O restante dos motores continua em Kotlin conforme a matriz de
migração.

Na Fase 3, o `atena-security` centraliza Ed25519, X25519, HPKE RFC 9180 em
modos base e autenticado (incluindo exportação de chave), HKDF-SHA256,
AES-256-GCM, Argon2id, JSON canônico e validação estrutural/downgrade do
envelope v2. O `:security` do SDK passou a gerar os bindings UniFFI e
empacotar/consumir as primitivas nativas; BouncyCastle permanece apenas como
oráculo independente nos testes. Formatos, AADs, info labels e respostas de
erro pública continuam iguais.

No início da Fase 5, o `atena-consistency` passa a concentrar a regra total e
determinística `streamWins`: maior relógio de escrita do app vence e, no
empate, vence o maior `originDeviceId` não vazio (ordem lexicográfica UTF-16,
idêntica em Kotlin e Rust). A coleta de remotos e a integração com Ktor/SQLite
permanecem em Kotlin até a Fase 6.

O Hub continua um projeto independente com cópia local de identificadores,
hash e regras de segurança; o build Docker não depende do SDK/Rust, e a
divergência é mitigada pelos mesmos contratos e vetores compartilhados.
