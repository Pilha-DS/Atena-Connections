# Security Core — migração compatível

## 1. Perfis de segurança

Cada stream/contexto tem um perfil monotônico:

| Perfil | Leitura | Escrita | Significado |
| --- | --- | --- | --- |
| `LEGACY` | v1 em claro | v1 em claro | Comportamento anterior; nenhum downgrade exigido |
| `MIGRATING` | v1 + envelope v2 | envelope v2 preferencial | Cópia legada preservada somente leitura |
| `SECURE` | somente envelope v2 | somente envelope v2 | Plaintext e envelope inferior são recusados |

O perfil viaja nos metadados do stream (`securityProfile`, `securityVersion`) e é validado pelo servidor e pelo cliente. O perfil nunca regride por escolha de cliente: `SECURE` é terminal. Rollback é permitido apenas antes da primeira escrita segura no contexto.

## 2. Bootstrap de identidades e credenciais

- O primeiro dispositivo gera a autoridade raiz Ed25519 localmente, cria sua identidade, recebe certificado autoassinado pela raiz e registra a chave pública raiz pinada no Hub (`PUT /api/v1/security/authority`).
- Tokens e senhas atuais continuam credenciais de **transporte** durante a transição. Eles nunca viram chave de conteúdo.
- Pareamentos atuais são convertidos em vínculo de identidade quando o dispositivo prova posse da credencial legada e passa pela política. Caso contrário, permanecem `LEGACY` explicitamente marcados.
- A autorização de conteúdo por aplicativo/contrato usa grants assinados; o token de transporte não concede acesso a conteúdo além do que o dispositivo consegue abrir localmente.

## 3. Migração incremental de dados

Para cada stream/contexto:

1. Verificar certificado, grant, época de revogação e chaves correntes do contexto.
2. Ler o snapshot/blob legado (sem apagar a origem).
3. Selar em envelope v2 com `K_g` do contexto e headers assinados.
4. Gravar o envelope preservando o original legado em modo somente leitura.
5. Reler o envelope, verificar assinatura/AAD e comparar com o dado legado.
6. Somente após a verificação, marcar o contexto/stream como `SECURE`.
7. Blobs seguem o mesmo fluxo em lotes; snapshots e blobs antigos não são apagados automaticamente.

Uma reinicialização após migração parcial retoma do último item persistido; operações são idempotentes por `opId`.

## 4. Bloqueio de downgrade e clientes antigos

- Stream em `SECURE` recusa push sem envelope v2 válido (HTTP 409 com `security downgrade rejected`) e não aceita `securityProfile` inferior.
- Envelope com versão, suíte, geração ou perfil inferior ao mínimo conhecido é rejeitado pelo cliente.
- Cliente antigo que envie plaintext recebe erro explícito e não sobrescreve o stream.
- Servidor valida apenas estrutura/versão do envelope e perfil; não tenta descriptografar.

## 5. Ordem de ativação e portões

1. Perfil `LEGACY` permanece o padrão; migração automática sobre dados existentes não é ligada sem aprovação explícita.
2. `MIGRATING` pode ser habilitado para novos contextos e para migração manual/opt-in.
3. A virada para `SECURE` só é habilitada após testes e aprovação do operador.
4. Nenhuma mudança destrutiva, exclusão de dados legados ou migração automática de produção é executada sem apresentar diff e obter autorização.

## 6. Persistência e retenção

- Persistência permanente no Hub continua desligada por padrão; ativação é escolha do aplicativo/desenvolvedor sujeita à política administrativa.
- Retenção é configurável por aplicativo e contrato e respeita o perfil criptográfico: nenhum segredo em claro é retido.
- Quórum de confirmação de exclusão segura permanece separado da autorização para exclusão.

## 7. Compatibilidade de banco

Migrações são aditivas (colunas com valor padrão, tabelas novas). Em Hub e Sync:

- `app_streams` ganha `security_profile TEXT NOT NULL DEFAULT 'LEGACY'` e `security_version INTEGER NOT NULL DEFAULT 0`;
- **Hub:** `security_authority`, `security_records` (registros assinados opacos), `security_totp`, `recovery_vaults`, `recovery_requests`, `security_audit`;
- **Sync:** `security_authority`, `security_records`, `recovery_vaults`, `recovery_requests`, `recovery_audit`, `account_totp`, `account_backup_codes` (persistência local opcional; o daemon continua sem chaves de conteúdo).

Bancos existentes continuam abrindo sem intervenção manual; o perfil inicial de todo stream existente é `LEGACY`. Rotas de segurança são additivas: `/api/v1/security/...` no Hub e `/v1/security/...` (e alias `/api/v1/security/...`) no Sync, com autenticação pelo token de transporte existente.
