# Estratégia de migração

## Regras gerais

- Migração incremental, testável e reversível.
- Não remover implementação Kotlin antes de validação equivalente.
- Não quebrar contrato público, formato persistido ou envelope criptográfico sem
  estratégia de migração, validação e recuperação.
- Cada etapa tem diff pequeno, testes próprios e possibilidade de rollback por
  reversão do commit correspondente.
- Embedded, Sync e Hub compartilham contratos; integração entre projetos ocorre
  por protocolo, não por import de build de outro projeto.
- Hub nunca recebe chaves privadas de conteúdo nem precisa descriptografar para
  armazenar ou retransmitir blocos.

## Fases

### Fase 0 — auditoria

Mapear arquitetura, duplicações, versões, contratos, formatos persistidos,
gargalos, testes e riscos. Registrar testes de base e benchmarks iniciais.
Entregáveis em `atena-core/docs/`.

### Fase 1 — fundação Rust

Criar Cargo Workspace, integração UniFFI/JNA, bindings Kotlin e primeira
operação real compartilhada. Validar Linux e preparar Android. A operação
escolhida nesta execução é hash SHA-256 incremental/streaming, preservando o
algoritmo e o formato atuais.

### Fase 2 — protocolo e processamento de arquivos

Migrar identificadores, validação, modelos e contratos preservando os campos
JSON existentes. Implementar streaming, buffers limitados, hash incremental e
manifestos de bloco. Avaliar tamanhos de bloco por benchmark (256 KiB a 8 MiB)
sem alterar divisão de arquivos já em distribuição. Substituir
progressivamente caminhos `ByteArray`/`readAllBytes` em `PeerRoutes`,
`FileBlobStore.read` e `AppStreamsApi` do Sync.

### Fase 3 — segurança

Migrar primitivas e contratos criptográficos mantendo compatibilidade com o
Security Core Kotlin: Ed25519, X25519, HPKE, HKDF-SHA256, AES-256-GCM, Argon2id,
JSON canônico, envelope v2 e formatos de cofre/keyring. Validar com vetores
compartilhados. Nunca inventar algoritmo criptográfico.

### Fase 4 — transferências avançadas

Retomada, persistência de progresso, transferência multifonte, redistribuição de
blocos e integração com Hub. Começar após estabilização do Block Engine. Trocas
de fonte preservam identidade, versão, integridade e autorização.

### Fase 5 — sincronização

Migrar replicação, consistência, políticas de confirmação e resolução de
conflitos, preservando níveis existentes (`MINIMAL`, `STANDARD`, `ENHANCED`,
`ADVANCED`) e a regra total `(updatedAt, originDeviceId)`. Resolver conflitos
que dependem de conteúdo descriptografado apenas em dispositivos autorizados.

### Fase 6 — runtime e armazenamento

Filas persistentes, ativação sob demanda, agrupamento de eventos, limites de
recursos, armazenamento compartilhado, seleção de rota. Preservar SQLite e
arquivos atuais; nunca abrir o mesmo armazenamento de forma concorrente e
incompatível entre Kotlin e Rust durante a transição.

### Fase 7 — Atena Sync

Integrar o Core consolidado, separar progressivamente o daemon Linux da GUI
Kotlin, manter o serviço Android como integração nativa e eliminar duplicação
entre `atena-sync/src/main` e `atena-sync/android/app/src/main`.

### Fase 8 — Atena Hub

Consolidar o Core no Hub. Avaliar migração do backend Ktor para Rust somente
depois dos resultados das fases anteriores, preservando APIs, banco, painel
administrativo e compatibilidade com clientes antigos.

## Rollback

- Cada fase é um conjunto de commits locais independente.
- Reverter um commit remove a integração nova; a implementação Kotlin anterior
  permanece no repositório até a validação de equivalência.
- Formatos persistidos não são alterados na mesma etapa que introduce um motor
  novo. Quando forem, a migração terá cópia, validação e recuperação explícitas.
- Banco e arquivos existentes nunca são sobrescritos silenciosamente.

## Critérios de aceite por etapa

- Build e testes do crate Rust alterado.
- `cargo fmt`, `cargo clippy`, `cargo test`.
- Testes Gradle dos módulos afetados e consumidores.
- Vetores compartilhados Kotlin/Rust quando houver contrato comum.
- Benchmark real registrado quando houver mudança de desempenho.
- Documentação e matriz de migração atualizadas no mesmo commit.
- Nenhum push, merge ou PR automático.

## Riscos atuais

| Risco | Mitigação |
| --- | --- |
| Divergência entre `atena-sync` local e `origin/main` | Não alterar nem resetar o submódulo nesta fase; documentar commits locais |
| Duplicação de regras no Hub | Migrar Protocol/Security Core na Fase 2/3 e validar com vetores |
| Cópias Android/Linux no Sync | Unificar em fase posterior sem mexer em UI |
| Memória alta em blobs | Migrar streaming e reduzir buffers por manifesto em fase própria |
| Criptografia incompatível | Preservar primitivas, AAD e JSON canônico com testes vetoriais |
| Android sem dispositivo de execução | Validar build/artefato; deixar teste funcional para o operador |
| Dependência nativa carregada pela JNA | Empacotar por plataforma e testar carga em build e runtime |

## Próxima fase recomendada

Fase 4 — Transfer Core avançado: retomada, persistência de progresso,
transferência multifonte e redistribuição de blocos sobre o manifesto v1 já
implementado, mantendo o streaming com buffer fixo e os contratos atuais.
Depois, ampliar a Fase 5 (replicação e conflitos) e a Fase 6 (runtime,
armazenamento e transporte) sobre os crates `atena-consistency` e
`atena-security` já criados.
