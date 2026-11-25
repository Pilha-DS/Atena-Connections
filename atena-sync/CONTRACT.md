# Atena Sync — contrato v0 (bus universal)

Texto para apps que falam com o daemon em `http://127.0.0.1:18765`.
Auth: `Authorization: Bearer <token>` (mesmo token de pareamento).

## Identidade

| Conceito | Onde vive | Papel |
| --- | --- | --- |
| `device_id` | meta do daemon | aparelho físico/VM |
| `instance_id` | tabela `instances` | processo/app no aparelho |
| `markers` | `instance_markers` | capacidades (`atena.notes`, `atena.agenda`, …) |
| token | meta `auth_token` | pareamento entre daemons |

Markers **não** concedem acesso. Entrega entre peers exige **grant** explícito
`(local_instance, remote_device[, remote_instance][, marker])`.

Markers canônicos (v0):

| Marker | App |
| --- | --- |
| `atena.notes` | Jotter |
| `atena.agenda` | Agenda (eventos) |
| `atena.agenda.timers` | Agenda (timers) |

## Ciclo de vida (instances)

1. App sobe → `GET /v1/setup` (loopback) → obtém token + URL.
2. App registra → `POST /v1/instances` (só loopback):

```json
{
  "instanceId": "jotter-<stable-id>",
  "name": "Jotter",
  "markers": ["atena.notes"],
  "enabled": true
}
```

3. Descoberta → `GET /v1/discover?marker=atena.notes` ou `POST /v1/discover`.
4. Atualiza markers → `PUT /v1/instances/{id}/markers`.
5. Sai → `DELETE /v1/instances/{id}` (opcional; órfãos não quebram sync legado).

Lista local (também usada por peers na LAN): `GET /v1/instances`.
Dispositivos: `GET /v1/devices` (local + peers mDNS).

## Eventos (loopback)

`GET /v1/events?since=<id>&wait=<ms>`

- Long-poll: se não há eventos, espera até `wait` (máx. 30000; `0` = imediato).
- Sequência **process-local** (reinicia com o daemon).
- Tipos: `instance.registered`, `instance.removed`, `instance.available`,
  `instance.unavailable`, `markers.updated`, `device.connected`,
  `device.disconnected`, `permissions.updated`, `message.received`,
  `message.delivered`, `transport.changed`.

Resposta:

```json
{ "events": [{ "id": 1, "type": "device.connected", "at": 0, "payload": "{...}" }], "nextSince": 1 }
```

## Messaging opaco (Fase B)

| Rota | Papel |
| --- | --- |
| `POST /v1/grants` | cria grant (loopback) |
| `GET /v1/grants` | lista grants |
| `DELETE /v1/grants/{id}` | revoga |
| `POST /v1/bus/send` | envia para uma instance |
| `POST /v1/bus/broadcast` | envia a todas com o marker |
| `GET /v1/bus/inbox?toInstanceId=` | subscribe/pull |
| `POST /v1/bus/ack` | marca entregue |
| `POST /v1/bus/deliver` | peer→peer (LAN; autenticado) |

Payload: `contentType` + `payloadBase64`. O daemon **não interpreta**.
Encaminhamento remoto usa a escada LAN já existente (`ConnectionManager` /
peers mDNS); hub ainda não transporta o bus.

## Sync Adapter legado (intacto)

Apps atuais continuam em:

| Stream | Rotas |
| --- | --- |
| jotter | `POST /api/v1/sync`, `POST /v1/streams/jotter/sync` |
| agenda | `POST /api/v1/tools/agenda/sync`, `POST /v1/streams/agenda/sync` |
| agenda-timers | `POST /api/v1/tools/agenda/timers/sync`, `POST /v1/streams/agenda-timers/sync` |

Essas rotas mantêm réplica LWW + cursores. A migração dos apps para markers +
messaging é **opt-in** (feature flag no cliente); aposentar a réplica só depois
que o caminho novo estiver estável.

## Feature flag nos apps

| Preferência | Default | Efeito |
| --- | --- | --- |
| `busMessagingEnabled` | `true` | Com daemon local: tenta sync opaco (discover + `send`/`inbox`). Se houver peers do marker e entrega remota OK, **pula** o Sync Adapter nessa rodada. Sem peers / falha → cai no `POST /api/v1/sync` (e rotas agenda). `ATENA_BUS_MESSAGING=0` força só adapter. |

Réplicas LWW no daemon **permanecem** como caminho de compat (adapter + hub). Remoção só depois do bus P2P estável em produção.

## Envelope opaco (apps)

| content-type | App |
| --- | --- |
| `application/vnd.atena.jotter.sync+json` | Jotter (`notes` + `deletions`) |
| `application/vnd.atena.agenda.sync+json` | Agenda eventos |
| `application/vnd.atena.agenda.timers.sync+json` | Agenda timers |
