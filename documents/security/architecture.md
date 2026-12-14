# Security Core — arquitetura

Este documento descreve o Security Core compartilhado do Atena Connections. Ele é a base criptográfica do SDK (`atena-sdk/security`, artefato `com.openappslabs.atena:atena-sdk-security`), consumido pelo próprio SDK, pelo Atena Sync e pelo Atena Hub por contrato de protocolo. O aplicativo continua falando apenas com a API de alto nível do SDK.

## 1. Princípios preservados

- O SDK é a única porta de integração dos aplicativos; nenhuma chave, algoritmo ou geração é exposta ao desenvolvedor.
- Criptografia automática e transparente: o app continua chamando `publish`, `remove`, `snapshot` e `syncNow`.
- Hub é opcional; Sync externo é independente e pode centralizar vários aplicativos; Embedded fica limitado ao ciclo de vida do app.
- Dados móveis continuam desligados por padrão e a persistência permanente no Hub continua desligada por padrão.
- Integração entre projetos é por contrato HTTP/arquivo; não há dependência de build entre Hub e SDK.
- Toda mudança é aditiva: perfis de segurança, rotas e tabelas novas não quebram clientes v1.

## 2. Fronteiras de confiança

| Entidade | Pode ver | Não pode ver |
| --- | --- | --- |
| Dispositivo | Suas chaves privadas, conteúdo destinado a ele, estado local autenticado | Chaves de outros dispositivos |
| Relacionamento Embedded | Conteúdo do contexto `(relação, app_id, atena_id, contract)` | Outros contratos, outras relações |
| Instância Atena Sync | Ciphertext, envelopes de chave opacos, metadados de transporte | Chaves de conteúdo dos aplicativos e identidades privadas |
| Atena Hub | Ciphertext, envelopes de chave endereçados, cofre cifrado, metadados de autorização | Chaves privadas, chaves de conteúdo, segredo de recuperação, cofre aberto |
| SDK | Material criptográfico em memória e em armazenamento protegido | Não entrega chaves ao aplicativo |

O Hub e o Sync podem observar identificadores, versões, gerações, tamanhos e horários. Eles não abrem conteúdo, não selam chaves de conteúdo em nome de dispositivos e não emitem certificados.

## 3. Identidade universal e separação de chaves

Cada dispositivo tem uma identidade lógica universal (`identityId`), com o `deviceId` legado como alias. A identidade contém dois pares de chaves independentes:

- **Ed25519** para assinar certificados, autorizações, revogações, envelopes e commits de rotação;
- **X25519** para acordo de chaves em HPKE, envelopes de chave e handshakes.

A chave X25519 nunca é derivada da Ed25519 e as duas nunca são usadas na função uma da outra.

Categorias de chave, com rótulos de KDF distintos:

1. Identidade do dispositivo (`Ed25519`, `X25519`).
2. Sessão/canal de transporte (derivada de HPKE + HKDF; nunca cifra conteúdo de aplicativo).
3. Conteúdo por contexto e geração (`K_g`, AES-256 aleatória).
4. Autorização (tokens de conta/daemon, certificados, grants e revogações assinados).
5. Recuperação (`T_g`, segredo de recuperação do cofre e chaves derivadas do cofre).

## 4. Contexto criptográfico

O identificador de contexto é `SHA-256` de uma tupla canônica com namespace explícito:

- **Embedded:** `("embedded", appId, atenaId, contract, relationId)` onde `relationId` ordena os dois `identityId`;
- **Sync externo:** conteúdo em `("sync", appId, atenaId, contract)`; o canal entre instâncias é um contexto separado `("sync-channel", instanceA, instanceB)`;
- **Hub:** conteúdo em `("hub", accountId, appId, atenaId, contract)`.

Assim Notes A ↔ Notes B e Agenda A ↔ Agenda B têm chaves e rotações independentes, e a chave de canal do Sync não abre conteúdo de nenhum aplicativo.

## 5. Envelope seguro v2

O payload v2 é um objeto JSON com envelope explícito e campos obrigatórios:

```json
{
  "format": "atena-envelope-v2",
  "version": 2,
  "suite": "X25519-HKDF-SHA256-AES256GCM",
  "contextId": "hex",
  "keyId": "hex",
  "generation": 1,
  "nonce": "base64",
  "header": { "...": "campos autenticados" },
  "ciphertext": "base64",
  "signature": "base64"
}
```

- O payload é selado com AES-256-GCM usando `K_g`.
- O nonce de 96 bits é único por chave: prefixo aleatório persistido de 8 bytes + contador monotônico de 4 bytes reservado antes do uso. O contador é persistido junto ao estado protegido e nunca é reutilizado após reinício ou restauração.
- A AAD vincula `contextId`, `keyId`, geração, `suite`, perfil de segurança, `appId`, `atenaId`, `contract`, `updatedAt`, `originDeviceId`, revisão, `opId` e época de política/revogação.
- A assinatura Ed25519 cobre a serialização canônica (JSON determinístico: chaves ordenadas, sem espaços, arrays preservados) de todo o envelope exceto o próprio campo `signature`. Qualquer alteração de metadados invalida AAD ou assinatura.
- Versão, suíte, geração e perfil inferiores ao mínimo conhecido são rejeitados. Campos desconhecidos são preservados por clientes v1, mas não alteram a interpretação no Security Core.

## 6. Primitivas e serialização

A pilha fixa `org.bouncycastle:bcprov-jdk18on:1.80.2` em JVM 17/21 e Android API 26+:

- Ed25519 e X25519 do lightweight API, em pares independentes;
- HPKE RFC 9180 com `DHKEM(X25519, HKDF-SHA256)`, `HKDF-SHA256` e `AES-256-GCM` nos modos base e auth;
- HKDF-SHA256 com `info` rotulado por domínio (`atena/v2/<domínio>`);
- AES-256-GCM para payload e envelopes;
- Argon2id apenas para passphrase opcional de baixa entropia; o segredo de recuperação de alta entropia vai direto para HKDF;
- `SecureRandom` do sistema para chaves, nonces, salts e identificadores secretos.

Serialização assinada usa JSON canônico em UTF-8. Datas e tamanhos são inteiros em milissegundos/bytes. Nenhum algoritmo, AEAD ou protocolo de acordo é inventado.

## 7. Proteção operacional

- **Autenticação mútua:** handshake verifica certificado, cadeia até a raiz pinada, capacidades, época de revogação, versão mínima, assinatura do transcript e vínculo ao contexto. Chaves efêmeras são novas por sessão (HPKE auth).
- **Anti-replay:** `opId` e sequência persistidos por remetente/contexto; duplicatas são idempotentes ou rejeitadas. Timestamp é apenas janela auxiliar.
- **Anti-rollback/downgrade:** gerações, épocas e sequência são monotônicas e assinadas. Após `SECURE`, escrita em plaintext ou perfil legado é recusada por clientes e servidores.
- **Armazenamento local:** Android usa Android Keystore para envolver a chave de armazenamento; JVM/Linux usa arquivo atômico `0600` em diretório privado, com SPI para protetor do sistema. Estados têm digest autenticado, contador monotônico e gancho de testemunha.
- **Transições:** toda rotação, distribuição e recuperação usa intenção persistida + confirmação atômica. Só confirma após persistência durável; operações são idempotentes por `opId`.
- **Relógio:** `updatedAt` prova autoria, não ordem. Geração, revogação, autorização e validade usam contadores/épocas assinados; prazos usam relógio injetado e, nas plataformas disponíveis, tempo monotônico/checkpoint do servidor.

## 8. API de alto nível

O SDK expõe estados de segurança em `ComponentStatus`/`SecurityState`:

- `SECURE`, `AUTHORIZATION_REQUIRED`, `KEY_EXPIRED`, `RECOVERY_REQUIRED`, `DEVICE_REVOKED`, `PAIRING_REQUIRED`.

Operações públicas: parear, aprovar pareamento, revogar dispositivo, solicitar recuperação, consultar estado de segurança, permissões e contratos, além de `publish`, `remove`, `snapshot` e `syncNow`. Não existe getter de chave, algoritmo, geração, nonce ou controle interno de rotação.

## 9. Isolamento por transporte

- **Embedded:** chave selada diretamente ao dispositivo par; sem daemon intermediário.
- **Sync externo:** instâncias autenticam identidades e derivam chave de canal para o trânsito. Envelopes de chave são endereçados a dispositivos, não a instâncias. A instância transporta/armazena ciphertext e registros assinados sem abrir o conteúdo.
- **Hub:** transporte autenticado por conta/token e armazenamento opaco. O token concede acesso ao stream no servidor, mas a autorização de conteúdo é local, verificada contra a raiz pinada e vinculada a `app_id`, `atena_id` e `contract`.
