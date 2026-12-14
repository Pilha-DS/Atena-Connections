# Security Core — cofre e recuperação manual

## 1. Objetivo e limites

O cofre de recuperação permite restaurar o acesso quando o usuário perde os dispositivos autorizados, sem dar ao Hub capacidade de abrir conteúdo. O Hub armazena apenas um cofre cifrado; nunca recebe segredo de recuperação, chave derivada, chave aberta ou material descriptografado.

Se o usuário perder todos os dispositivos autorizados e não possuir o segredo de recuperação (nem outro fator criptográfico independente), os dados cifrados são definitivamente irrecuperáveis. Não existe chave mestra administrativa, backdoor nem recuperação silenciosa.

## 2. Conteúdo do cofre

O payload em claro contém somente o necessário para restaurar o acesso:

- semente/chave privada da autoridade raiz Ed25519 (ou delegação de recuperação autorizada);
- referências de conta, política e época de autoridade/revogação;
- material dos contextos correntes (gerações `K_g`/`T_g` e registros de recuperação necessários) para o novo dispositivo emitir/receber autorizações vigentes.

Não contém senha da conta, tokens de sessão reutilizáveis nem chaves de transporte de terceiros.

## 3. Segredo de recuperação e derivação

- Na configuração, o cliente gera 256 bits aleatórios (`SecureRandom`), exibidos uma única vez em formato legível/QR. O segredo nunca é enviado ao Hub.
- **Sem passphrase:** `chave_cofre = HKDF-SHA256(ikm = segredo, salt = salt_aleatório, info = "atena/v2/vault:" + accountId + ":" + vaultId)`.
- **Com passphrase opcional de baixa entropia:** `chave_passphrase = Argon2id(passphrase, salt, secret = chave_derivada_do_segredo, memória, iterações, paralelismo)` com parâmetros versionados no cofre e calibrados por plataforma.
- A senha de login nunca é usada como chave criptográfica.
- O cofre é selado com AES-256-GCM. A AAD vincula `accountId`, `vaultId`, `version`, `authorityEpoch`, `policyVersion` e identificador da conta. O cabeçalho do cofre guarda KDF, parâmetros, salt e nonce; o ciphertext carrega a tag GCM.

### Formato do registro cifrado

```json
{
  "format": "atena-recovery-vault-v1",
  "accountId": "1",
  "vaultId": "hex",
  "version": 3,
  "authorityEpoch": 7,
  "policyVersion": 1,
  "kdf": "HKDF_SHA256 | ARGON2ID_HKDF_SHA256",
  "salt": "base64",
  "nonce": "base64",
  "ciphertext": "base64",
  "payloadSha256": "hex",
  "createdAt": 0
}
```

`payloadSha256` é conferido após abrir, como defesa em profundidade. A autenticação real é o GCM com AAD; o Hub não consegue forjar um cofre válido sem o segredo.

## 4. Criação e atualização

1. O cliente gera segredo, `vaultId` e `version = 1`.
2. Monta o payload, sela e envia ao Hub com token da conta.
3. Cada rotação relevante gera `version + 1`, novos envelopes da geração corrente, nova época e novo nonce, e faz upload.
4. O Hub recusa sobrescrever com versão menor ou igual à armazenada (HTTP 409).
5. O segredo de recuperação pode ser rotacionado gerando novo cofre e invalidando o anterior.

## 5. Fluxo de recuperação manual

1. O usuário solicita explicitamente a recuperação no cliente.
2. O cliente autentica a conta no Hub por canal TLS e emite token de sessão curta; não usa a senha como chave.
3. O cliente cria uma solicitação de recuperação (`POST /api/v1/recovery/requests`) apresentando segundo fator válido (TOTP ou código de backup; WebAuthn/passkey quando suportado). O Hub exige segundo fator configurado e válido, aplica rate limit e registra auditoria sem segredos. Conta autenticada sozinha não basta para obter o cofre.
4. O Hub devolve `requestId` de curta duração (5 minutos). O cliente baixa o cofre cifrado com `GET /api/v1/recovery/vault` e o `requestId`.
5. O cliente digita o segredo de recuperação localmente. O segredo não trafega para o servidor.
6. O cliente abre o cofre localmente, valida assinaturas, geração/época, hash e a lista de revogações mais recente conhecida.
7. O cliente cria nova identidade/chave de dispositivo, obtém envelopes correntes e restabelece apenas autorizações vigentes e não revogadas, emitindo registros de auditoria sem segredos.
8. Tokens usados na recuperação são de curta duração e devem ser revogados/rotacionados ao final.

## 6. Revogações, cópias antigas e ataques

- **Revogações permanecem válidas:** a autorização efetiva é a interseção dos grants com a época de revogação mais recente. O cofre restaura posse de chaves, não reemite permissões revogadas. Identidades/credenciais revogadas são tombstoned e não reabilitadas.
- **Cópia antiga do cofre:** o cliente rejeita versão ou época menor que o checkpoint monotônico conhecido e verifica o log assinado de revogações; grants precisam de época compatível. O Hub recusa versão inferior. Checkpoints locais/peer reduzem o risco de rollback do banco do Hub.
- **Força bruta:** segredo de 256 bits inviabiliza adivinhação; passphrase opcional usa Argon2id com custo calibrado, salt único, limite de tentativas no cliente e rate limit no Hub. Erros não distinguem segredo errado de cofre adulterado.
- **Substituição:** AAD e assinatura vinculam conta, `vaultId`, versão e política; cofre de outra conta ou adulterado falha na autenticação.
- **Rollback:** versões e épocas monotônicas, hash de integridade e checkpoint assinado. A limitação de rollback completo de um servidor malicioso sem testemunha externa está registrada no threat model.
- **Reutilização de credenciais:** cada recuperação usa novas efêmeras e nova identidade de dispositivo; o cofre novo tem novo `vaultId`/versão/nonce.

## 7. Rotas do Hub

| Método e rota | Autenticação | Função |
| --- | --- | --- |
| `PUT /api/v1/recovery/vault` | Bearer da conta | Armazena cofre cifrado; versão precisa ser maior que a atual |
| `GET /api/v1/recovery/vault` | Bearer + `X-Atena-Recovery-Request` válido | Devolve cofre cifrado e metadados |
| `POST /api/v1/recovery/requests` | Bearer + segundo fator no corpo | Cria solicitação explícita de curta duração e audita |
| `POST /api/v1/auth/totp/setup` / `confirm` | Bearer | Configura TOTP e códigos de backup (hash) |
| `GET /api/v1/recovery/audit` | Bearer | Lista eventos de auditoria sem segredos |

O Hub não abre o cofre em nenhum momento.
