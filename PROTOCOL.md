# Atena Protocol v1 — sincronização universal

Contrato único de sincronização dos três métodos do ecossistema Atena:

- **Sync Embedded** — motor dentro do próprio app (`atena-sdk`), par a par na
  LAN, sem serviço e sem servidor.
- **Atena Sync** — daemon local compartilhado por todos os apps, custo
  operacional zero (LAN, AP privado e o que vier depois).
- **Atena Hub** — infraestrutura centralizada, multiusuário, pela internet.

O aplicativo escolhe **qualquer combinação** dos três (um, dois ou todos). Os
três falam **exatamente o mesmo contrato**, então o app não precisa de um
cliente de sincronização por método: muda apenas a URL base e a credencial.

O código compartilhado fica em [`atena-sdk/`](atena-sdk) (`atena-sdk-core`,
`atena-sdk-android`, `atena-sdk-jvm`). Daemon, Hub e apps consomem o mesmo
artefato.

### Matriz dos métodos

| | Embedded | Atena Sync | Atena Hub |
| --- | --- | --- | --- |
| Onde roda | dentro do app | processo compartilhado na máquina | servidor remoto |
| Alcance | LAN | LAN / AP privado | qualquer rede |
| Custo operacional | zero | zero | infraestrutura |
| Autenticação | token de pareamento do app | token de pareamento do daemon | conta + token por aparelho |
| Depende de internet | não | não | sim |
| Custo por app | descoberta/porta por app | compartilhado | compartilhado |
| Funciona sem o app aberto | não | sim (autostart) | sim |

### Camada de integração compartilhada (SDK)

Os apps consomem a fachada única `AtenaSync` do `atena-sdk`: ela registra
streams e callbacks, publica/remove snapshots e decide entre os métodos conforme
a política (`AUTO` prioriza o `SERVICE` e suprime `EMBEDDED`/`HUB` redundantes;
`MANUAL` segue a ordem configurada), a autorização e a política de rede.

- **Rede:** Wi‑Fi/LAN por padrão; celular, rede medida e VPN/desconhecida são
  bloqueados antes da requisição e revalidados durante transferências. Rotas
  locais (loopback do daemon, LAN/AP) não gastam dados móveis.
- **Eventos e estados:** mudanças locais, peers, rede e pedidos manuais são
  debounced; estados padronizados `STOPPED`, `STANDBY`, `ACTIVE` e `WAITING`
  (com backoff) substituem loops de polling. A disponibilidade leve é separada do
  processamento pesado.
- **Outbox durável:** cada escrita é persistida como `ACCEPTED` e só vira
  `DELIVERED` após confirmação de um destino realmente alcançado; round embedded
  sem peers não limpa a fila.
- **Replicação por destino no daemon:** LAN e Hub têm estado de geração próprio
  (`lan`, `hub`). Sucesso na LAN não apaga a pendência do Hub; o Hub roda quando
  seu intervalo vence, mesmo com edições LAN frequentes.

### Regra antiloop (vale para os três)

`updatedAt` é o **relógio de escrita do app**, nunca o do sync. Um pull copia o
relógio do vencedor e **não** gera push; só uma edição do usuário cria um
`updatedAt` novo. Assim, ligar os três métodos ao mesmo tempo converge e para,
em vez de ficar em vaivém.

O servidor **não interpreta o conteúdo**: ele entende o envelope (identidade,
relógio, revisão) e guarda `data` byte a byte. O formato dos dados e o merge são
responsabilidade do aplicativo, dentro do `contract` dele.

---

## 1. Identidade

| Conceito | Quem define | Formato | Papel |
| --- | --- | --- | --- |
| `app_id` | desenvolvedor do app | `^[a-z][a-z0-9]*(\.[a-z0-9][a-z0-9_-]*)+$`, até 128 | identidade do aplicativo, ex.: `com.fossify.calendar` |
| `atena_id` | desenvolvedor do app | `^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$` | conjunto de dados compartilhado entre instâncias compatíveis, ex.: `atena_adwnd2qoi21n1902e0o2iqdan992e3` |
| `contract` | desenvolvedor do app | `^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+@[0-9]+$`, até 160 | versão do formato de `data`, ex.: `com.fossify.calendar/events@1` |
| `user_token` | Hub (login) ou Sync (pareamento) | opaco, ≥ 32 caracteres | credencial do usuário; vai em `Authorization: Bearer <token>` |

Regras:

- `app_id` e `atena_id` são **obrigatórios** em toda operação de stream.
- O par `(user_id, app_id, atena_id)` é a chave de isolamento no Hub; no Sync o
  `user` é o dono do daemon (o token de pareamento).
- `atena_id` é público entre instâncias que já compartilham a mesma conta; não
  use segredo nele.

### Recomendação de geração do `atena_id`

```text
atena_ + 32 caracteres de [a-z0-9] (aleatório)
```

Não é obrigatório o prefixo, mas ele evita colisão com identificadores locais do
app e deixa claro no painel o que é um stream universal.

---

## 2. Envelope

### Rotas (idênticas no Hub e no Sync)

| Método | Rota | Efeito |
| --- | --- | --- |
| `GET` | `/api/v1/apps` | lista os streams visíveis ao token |
| `GET` | `/api/v1/apps/{app_id}/{atena_id}` | snapshot atual (com `ETag`/`304`) |
| `POST` | `/api/v1/apps/{app_id}/{atena_id}` | envia o snapshot |
| `DELETE` | `/api/v1/apps/{app_id}/{atena_id}` | marca o stream como removido (tombstone) |
| `PUT` | `/api/v1/apps/{app_id}/{atena_id}/blobs/{nome}` | envia um arquivo |
| `GET` | `/api/v1/apps/{app_id}/{atena_id}/blobs/{nome}` | baixa o arquivo (`ETag`/`304`) |
| `HEAD` | `/api/v1/apps/{app_id}/{atena_id}/blobs/{nome}` | metadados do arquivo |
| `DELETE` | `/api/v1/apps/{app_id}/{atena_id}/blobs/{nome}` | remove o arquivo |

No Hub a URL base é o servidor (`https://hub.exemplo.com`); no Sync é o daemon
local (`http://127.0.0.1:18765`).

### Push (`POST`)

```json
{
  "contract": "com.fossify.calendar/events@1",
  "updatedAt": 1730000000000,
  "baseRevision": 42,
  "originDeviceId": "android-1",
  "force": false,
  "data": { "events": [] }
}
```

| Campo | Obrigatório | Significado |
| --- | --- | --- |
| `contract` | sim | formato de `data`; o servidor só compara strings |
| `updatedAt` | sim | relógio do aplicativo, em epoch millis; decide o LWW |
| `data` | sim | JSON opaco, até `maxSnapshotBytes` |
| `baseRevision` | não | revisão em que o app baseou a escrita; diverge → `409` |
| `originDeviceId` | não | desempate estável da replicação (ver §3) |
| `force` | não | ignora `baseRevision` e a checagem de contrato |

Um push sem `data` é inválido (`400`). `data` pode ser `null` explicitamente só
quando o stream está sendo esvaziado de propósito; o estado vazio canônico é
decidido pelo app.

### Resposta

```json
{
  "appId": "com.fossify.calendar",
  "atenaId": "atena_adwnd2qoi21n1902e0o2iqdan992e3",
  "revision": 43,
  "contract": "com.fossify.calendar/events@1",
  "updatedAt": 1730000000000,
  "serverTime": 1730000000123,
  "originDeviceId": "android-1",
  "deleted": false,
  "data": { "events": [] }
}
```

`revision` é monotônica **por stream**, não global. `serverTime` permite ao app
avisar sobre relógio errado (o LWW é decidido pelo relógio dele).

### `GET`

Devolve o mesmo objeto (sem `serverTime` prefixado é aceito, mas os dois campos
vêm). Cabeçalhos:

```text
ETag: "43-9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"
Cache-Control: no-store
```

`If-None-Match` com o mesmo `ETag` responde **304** sem corpo.

Um stream inexistente responde **404**; um stream marcado como removido
responde **200** com `deleted: true` e `data: null` (o tombstone precisa
chegar ao outro aparelho; 404 esconderia a remoção).

### `DELETE`

Grava um tombstone: `deleted = true`, `data = null`, `revision + 1`,
`updatedAt = agora` (ou o `updatedAt` enviado em `?updatedAt=`). Responde o
snapshot tombstone. Um push posterior com `updatedAt` maior **ressuscita** o
stream.

### Lista (`GET /api/v1/apps`)

```json
{
  "streams": [
    {
      "appId": "com.fossify.calendar",
      "atenaId": "atena_adwnd2qoi21n1902e0o2iqdan992e3",
      "contract": "com.fossify.calendar/events@1",
      "revision": 43,
      "updatedAt": 1730000000000,
      "sizeBytes": 8123,
      "deleted": false,
      "serverTime": 1730000000123
    }
  ]
}
```

A lista **não** inclui `data`: ela serve para o app descobrir o que existe, a GUI
mostrar atividade e o Sync negociar com pares. `data` só sai no `GET` do stream.

---

## 3. Convergência

O modelo é *last write wins* (LWW) sobre o **snapshot inteiro**. O app é dono do
merge dentro do `contract` dele; o servidor só guarda a versão vencedora.

1. **Push aceito** quando `updatedAt` enviado é **maior** que o armazenado.
2. **Push ignorado** (mesmo `200`) quando é igual ou menor: a resposta traz o
   snapshot do servidor, então quem perdeu converge na mesma rodada — não há
   segundo round-trip.
3. **Tombstone** vence enquanto for mais novo: `updatedAt` do push precisa ser
   maior que a do tombstone para ressuscitar.
4. **Empate de `updatedAt`** (comum na replicação entre pares, que copia o
   relógio do autor): desempata por `originDeviceId` em ordem lexicográfica
   crescente. O maior vence. Sem `originDeviceId`, o snapshot atual fica
   (o servidor nunca sobrescreve com empate).
5. **`baseRevision`** existe para o app que quer merge, não LWW cego: se a
   revisão atual do servidor for diferente, responde **409** com o snapshot
   vencedor no corpo. O app faz o merge do contrato e reenvia com
   `baseRevision` atualizado (ou `force: true` para impor a versão dele).
6. **`contract` divergente**: o servidor não abre o payload, então não pode
   migrar. Push com `contract` diferente do armazenado responde **409** com o
   snapshot atual; o app decide (migrar e reenviar, ou `force`).

O servidor nunca altera `data`, `contract`, `updatedAt` nem `originDeviceId` de
um push aceito — só `revision` e `serverTime`.

### Replicação entre pares (Atena Sync)

Dois Sync com o mesmo par `(app_id, atena_id)` convergem pelo mesmo critério,
aplicado dos dois lados:

```text
vence o maior (updatedAt, originDeviceId)
```

Como o critério é total e determinístico, dois pares chegam ao mesmo vencedor
sem coordenação e sem ping-pong. É por isso que o Sync **exige**
`originDeviceId` no push de replicação (apps locais podem omitir: o daemon
preenche com o próprio `deviceId`).

---

## 4. Arquivos (blobs)

Bytes grandes não passam por JSON. O blob pertence ao stream
`(app_id, atena_id)` e é endereçado por conteúdo.

```bash
curl -X PUT 'http://hub/api/v1/apps/com.fossify.calendar/atena_7f3a9c/blobs/2026/ferias.jpg' \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: image/jpeg' \
  --data-binary @ferias.jpg
```

| Item | Regra |
| --- | --- |
| nome | `^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$`, sem `/` (nada de traversal) |
| tamanho máximo | `maxBlobBytes` (Hub padrão 256 MB) |
| `ETag` | SHA-256 do conteúdo |
| deduplicação | o mesmo conteúdo é gravado uma vez; remover um nome não afeta os outros |
| remoção | `DELETE` marca `deleted: true`; o `GET` passa a responder 404 |
| isolamento | o blob é do par `(user, app_id, atena_id)`; um token não alcança outro |

O stream precisa existir antes do primeiro arquivo (`POST` do snapshot), para
que um `app_id`/`atena_id` digitado errado não crie lixo: sem o stream, o `PUT`
responde **404**.

Resposta do `PUT`:

```json
{
  "appId": "com.fossify.calendar",
  "atenaId": "atena_7f3a9c",
  "name": "2026/ferias.jpg",
  "hash": "9f86d081…",
  "size": 481203,
  "contentType": "image/jpeg",
  "createdTime": 1730000000000,
  "updatedTime": 1730000000000,
  "deleted": false
}
```

---

## 5. Autenticação

### Hub (multiusuário)

| Método | Rota | Efeito |
| --- | --- | --- |
| `GET` | `/api/v1/auth/mode` | `{signup, passwordMin}` sem autenticação |
| `POST` | `/api/v1/auth/register` | cria conta; só com cadastro público |
| `POST` | `/api/v1/auth/login` | `{username, password, label}` → token novo |
| `POST` | `/api/v1/auth/logout` | revoga o token da requisição |
| `GET` | `/api/v1/me` | usuário + resumo dos streams |

```bash
curl -s -X POST http://hub/api/v1/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"maria","password":"SUA_SENHA","label":"celular"}'
```

```json
{
  "token": "…64 caracteres hex…",
  "userId": 3,
  "username": "maria",
  "label": "celular",
  "serverTime": 1730000000123
}
```

- O token é mostrado **uma única vez**. O servidor guarda só o SHA-256 dele.
- Um token por aparelho: revogar um não derruba os outros.
- Modo de cadastro (`ATENA_SIGNUP`): `controlled` (padrão) = só o admin cria
  usuários; `public` = `/api/v1/auth/register` aberto.
- Senha: mínimo configurável (`ATENA_PASSWORD_MIN`, padrão 10), guardada como
  PBKDF2-HMAC-SHA256 (600 000 iterações, salt aleatório por usuário).
- Login e cadastro têm rate limit (429) e respondem `Cache-Control: no-store`.

### Sync (pareamento)

O `user_token` é o token de pareamento do daemon: o mesmo `Authorization: Bearer`
das rotas atuais. `GET /v1/setup` (loopback) devolve token + URL para os apps.

---

## 6. Erros

| Código | Quando | Corpo |
| --- | --- | --- |
| `400` | identidade/serie inválida, `data` ausente, JSON malformado | `{"error": "..."}` |
| `401` | token ausente, inválido ou revogado | `{"error": "..."}` |
| `403` | token válido sem permissão para o recurso (escopo do Hub) | `{"error": "..."}` |
| `404` | stream inexistente, ou de outro usuário (não revelamos a existência) | `{"error": "..."}` |
| `409` | `baseRevision` ou `contract` divergente | `{"error": "...", "snapshot": { … }}` |
| `413` | `data` ou arquivo acima do limite | `{"error": "..."}` |
| `429` | rate limit de login/cadastro | `{"error": "..."}` |
| `500` | falha interna | `{"error": "..."}` |

O `409` traz o snapshot vencedor em `snapshot`, no mesmo formato do `GET`, para o
app fazer o merge sem uma segunda requisição.

---

## 7. Limites e configuração

Cada implementação expõe os nomes abaixo; o Hub lê do ambiente e o Sync do
próprio ambiente/banco.

| Nome | Padrão | Para que serve |
| --- | --- | --- |
| `ATENA_MAX_SNAPSHOT_KB` | `8192` | teto do `data` de um stream |
| `ATENA_MAX_BLOB_MB` | `256` | teto de um arquivo |
| `ATENA_SIGNUP` | `controlled` | `public` habilita `/api/v1/auth/register` |
| `ATENA_PASSWORD_MIN` | `10` | comprimento mínimo da senha |

O snapshot tem teto porque é um documento de estado, não um dump de gigabytes.
Para volume grande, o app quebra o estado em vários `atena_id` ou manda os
pedaços binários como blobs.

---

## 8. Escolha do método no aplicativo

| Modo | URL base | Credencial | Quando usar |
| --- | --- | --- | --- |
| só Hub | servidor do Hub | token de login | aparelhos em redes diferentes |
| só Sync | `127.0.0.1:18765` | token de pareamento | mesma LAN/AP, custo zero |
| ambos | as duas | as duas | Sync para o dia a dia, Hub como fallback |

Nos dois casos o app usa **o mesmo cliente**: `GET`/`POST` em
`/api/v1/apps/{app_id}/{atena_id}`. No modo "ambos", ele mantém os dois
replicados e deixa o critério de §3 convergir; não existe coordenação entre Hub
e Sync, e nenhum dos dois é fonte de verdade — o app é.

Quando o app também enxerga o daemon local, a escolha do caminho **não** é mais
"o primeiro disponível": o SDK pontua os métodos (`p2p_lan`, `p2p_ap_*`,
`sync_p2p_lan`, `sync_p2p_ap_*`, `client_*`, `p2p_remote`, `hub`) com a tabela de pesos e aplica histerese,
permanência mínima e cooldown. O resultado é o mesmo em qualquer app porque o
cálculo vive em `atena-sdk` (`selection`); a tabela de pesos e o diagnóstico
por peer estão em [Atena Sync](documents/Atena-Sync.md#seleção-de-transporte-por-peso).

### Exemplo mínimo (shell)

```bash
# enviar estado (LWW pelo updatedAt do app)
curl -s -X POST "http://127.0.0.1:18765/api/v1/apps/com.exemplo.tarefas/atena_minha123" \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"contract":"com.exemplo.tarefas/items@1","updatedAt":1730000000000,
       "data":{"items":[{"id":"1","texto":"comprar pão","feito":false}]}}'

# ler o estado atual
curl -s "http://127.0.0.1:18765/api/v1/apps/com.exemplo.tarefas/atena_minha123" \
  -H "Authorization: Bearer $TOKEN"
```

---

## 10. Presença, rendezvous e relay (Hub)

Rotas aditivas em `/api/v1`, sempre escopadas pela conta do token: dois usuários
no mesmo hub não se enxergam. Todas exigem `Authorization: Bearer $TOKEN`.

### Presença

| Rota | Método | Corpo | Resposta |
| --- | --- | --- | --- |
| `/api/v1/presence` | PUT | `deviceId, deviceName, lanHost, lanPort, endpoint?, apRole, capabilities[], ttlSeconds` | `{devices: [], serverTime}` |
| `/api/v1/presence` | GET | — | `{devices: [{deviceId, deviceName, lanHost, lanPort, endpoint, apRole, capabilities[], lastSeenAt, expiresAt}], serverTime}` |

`deviceId` no formato `xx_<id>`; `ttlSeconds` entre 15 e 600. `endpoint` em
branco é preenchido com o endereço que o hub observou (dica, não garantia atrás
de NAT). `apRole` é `host`, `client` ou vazio.

### Rendezvous

| Rota | Método | Corpo | Resposta |
| --- | --- | --- | --- |
| `/api/v1/rendezvous` | POST | `toDeviceId, offer, ttlSeconds?` | `{id, expiresAt}` |
| `/api/v1/rendezvous/{id}` | GET | — | `{id, offer, answer?, expiresAt}` |
| `/api/v1/rendezvous/{id}/answer` | POST | `answer` | `{id, expiresAt}` |

TTL curto (até 120 s). Serve para trocar endereço/credencial de um caminho
direto; o `answer` é lido por quem fez a oferta.

### Relay de fallback

| Rota | Método | Corpo | Resposta |
| --- | --- | --- | --- |
| `/api/v1/relay/{deviceId}` | POST | `frame, ttlSeconds?` | `{id, expiresAt}` |
| `/api/v1/relay/{deviceId}?since=<id>` | GET | — | `{frames: [{id, frame, createdAt}]}` |
| `/api/v1/relay/{deviceId}?through=<id>` | DELETE | — | `{dropped}` |

O frame é opaco para o hub. Tetos: **256 KiB por frame**, **500 frames na fila**
e TTL de até **300 s**. Fila cheia responde erro; o emissor deve voltar depois
respeitando o backoff. O `frame` carrega o mesmo envelope de stream assinado com
`opId` (seção 4) — o hub não interpreta.

---

## 11. `opId` e deduplicação

Todo frame de stream leva `opId` único por operação. O receptor guarda os ids
aplicados e descarta repetição, o que torna retry por qualquer lane (direto,
AP ou relay) idempotente. A fila persistente de transferências pesadas dos apps
usa o mesmo `opId`, então drenar depois de bloquear não duplica conteúdo.

---

## 12. Compatibilidade

- As rotas legadas continuam existindo nos dois servidores:
  `POST /api/v1/sync` (notas), `/api/v1/tools/agenda/sync`,
  `/api/v1/tools/agenda/timers/sync` (Hub e Sync) e
  `/api/v1/store/{ns}/{colecao}/sync` + `/api/v1/blobs/*` (só Hub).
- `/api/v1/apps/*` é aditivo: um app novo nasce nele sem esperar release do
  servidor.
- Presença, rendezvous e relay são aditivos: cliente antigo ignora e continua
  sincronizando pela LAN.
- A migração dos dados legados (`notes`, `agenda_events`, timers) para streams
  universais é trabalho dos apps, numa fase seguinte, usando o próprio
  `contract`.

---

## 13. Security Core (aditivo)

Documentação completa em [`documents/security/`](documents/security).

### Perfil de segurança e envelope v2

`AppStreamDto`, `AppStreamSummaryDto` e `AppStreamPushRequest` aceitam dois
campos opcionais (default preserva o comportamento v1):

| Campo | Padrão | Valores |
| --- | --- | --- |
| `securityProfile` | `LEGACY` | `LEGACY`, `MIGRATING`, `SECURE` |
| `securityVersion` | `0` | `0` (v1), `2` (envelope v2) |

Em `SECURE`, `data` precisa ser um envelope v2 estruturalmente válido:
`format = "atena-envelope-v2"`, `version >= 2`, `suite`, `contextId`, `keyId`,
`generation >= 1`, `nonce`, `header`, `ciphertext` (base64) e `signature`
(base64). O servidor não descriptografa nem possui chaves; apenas recusa
plaintext, perfil inferior e envelope malformado. A resposta é `409` com
`error = "security downgrade rejected"` e o snapshot vencedor.

### Rotas aditivas do Hub

| Rota | Método | Autenticação | Função |
| --- | --- | --- | --- |
| `/api/v1/security/authority` | PUT/GET | Bearer da conta | Registra/lê chave pública raiz Ed25519 pinada (época monotônica) |
| `/api/v1/security/records` | POST/GET | Bearer da conta | Guarda/lê registros assinados opacos (certificados, grants, revogações, envelopes de chave, commits) |
| `/api/v1/security/recovery/totp/setup` / `confirm` / `status` | POST/POST/GET | Bearer | Configura TOTP, confirma código e devolve códigos de backup; consulta status |
| `/api/v1/security/recovery/request` | POST | Bearer + TOTP/código de backup | Solicita leitura do cofre com segundo fator; devolve `requestId` curto de uso único |
| `/api/v1/security/recovery/vault` | PUT/GET | Bearer (GET exige `X-Atena-Recovery-Request`) | Guarda cofre cifrado com versão/época monotônicas; leitura exige token de recuperação válido |
| `/api/v1/security/audit` | GET | Bearer | Auditoria de segurança sem segredos |

### Rotas aditivas do Sync

| Rota | Método | Autenticação | Função |
| --- | --- | --- | --- |
| `/v1/security/status` | GET | Token de transporte | Identidade do daemon, canais ativos e contagem de registros |
| `/v1/security/records` | POST/GET | Token de transporte | Guarda/lê registros assinados opacos para entrega offline |
| `/v1/security/handshake/offer` | POST | Token de transporte | Gera oferta de handshake para o contexto de canal entre instâncias |
| `/v1/security/handshake/accept` | POST | Token de transporte | Aceita oferta, devolve transcript assinado e deriva chave de canal |
| `/v1/security/handshake/complete` | POST | Token de transporte | Completa o handshake do iniciador e obtém o canal |

As rotas do Sync também respondem no alias `/api/v1/security/...`.

O canal do Sync protege o trânsito e nunca é usado como chave de conteúdo; os
envelopes de chave continuam endereçados aos dispositivos.

### Erros aditivos

| HTTP | `error` | Quando |
| --- | --- | --- |
| 400 | `invalid secure envelope` | Primeiro push em `SECURE` com envelope malformado |
| 409 | `security downgrade rejected` | Push em stream `SECURE` sem envelope v2 válido ou com perfil inferior |
| 409 | `recovery vault version conflict` | Upload de cofre com versão menor ou divergente |
| 403 | `second factor not configured` | Solicitação de recuperação sem TOTP confirmado |
| 401 | `invalid recovery code` | TOTP/código de backup incorreto |
| 403 | `recovery authorization required` / `recovery authorization invalid` | Leitura do cofre sem token, token expirado, consumido ou de outra conta |
| 429 | `too many attempts, wait a minute` | Tentativas excessivas de segundo fator/recuperação |
