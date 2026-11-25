# Atena Sync

Daemon local de sincronização do monorepo Atena. Os apps (Jotter, Agenda)
continuam **local-first** no SQLite deles; este processo só mantém
**réplicas de retransmissão** e escolhe o melhor canal.

O [Atena Hub](../atena-hub) é **fallback de internet** — apps **não** falam com
o hub direto: configuram o hub no daemon (`PUT /v1/hub`) e o daemon decide se
usa Wi‑Fi ou celular conforme os toggles de transporte.

## Portas

| Porta | Bind | Uso |
| --- | --- | --- |
| `18765` | `127.0.0.1` | API para apps locais |
| `18766` | `0.0.0.0` | Peers na LAN |

## Transportes (ligáveis/desligáveis)

| id | Default | Papel |
| --- | --- | --- |
| `lan` | on | Peer mDNS na rede local |
| `hub_wifi` | on | Hub quando a rede não é celular |
| `hub_cellular` | **off** | Hub em dados móveis |
| `wifi_direct` | off | Não implementado |
| `bluetooth` | off | Não implementado |

Escada no mesmo ciclo: `LAN → hub_wifi → hub_cellular` (pula o que estiver
desligado ou em backoff).

```bash
# listar
curl -s -H "Authorization: Bearer $TOKEN" http://127.0.0.1:18765/v1/transports

# desligar hub celular (já é o default) e manter LAN + hub Wi‑Fi
curl -s -X PUT -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"lan":true,"hub_wifi":true,"hub_cellular":false}' \
  http://127.0.0.1:18765/v1/transports
```

Bootstrap opcional: `ATENA_SYNC_TRANSPORTS=lan,hub_wifi`.

## Streams

| Stream | Rotas |
| --- | --- |
| jotter | `POST /api/v1/sync`, `POST /v1/streams/jotter/sync` |
| agenda | `POST /api/v1/tools/agenda/sync`, `POST /v1/streams/agenda/sync` |
| agenda-timers | `POST /api/v1/tools/agenda/timers/sync`, `POST /v1/streams/agenda-timers/sync` |

Docs ainda **não** entra neste daemon.

## Requisitos

- JDK 21+
- Rede local (mDNS/`avahi` ajuda; desliga com `ATENA_SYNC_DISABLE_MDNS=1`)

## Instalar (Linux)

```bash
cd atena-sync
./install.sh
```

```bash
./install.sh uninstall          # remove binário/autostart; preserva dados
./install.sh uninstall --purge  # também apaga config/DB
```

Autostart: `~/.config/autostart/atena-sync.desktop`.
Console no menu: **Atena Sync** / **Atena Sync — console** (app Compose em
`~/.local/opt/atena-sync-ui/`).
Dados: `~/.local/share/atena-sync/`. Daemon: `~/.local/opt/atena-sync/`.

A GUI tem três menus (estilo KDE): **Dashboard** (gráfico de syncs), **Sync**
(dispositivos linkados, pedidos, token manual, transportes) e **Apps**.

## Pareamento (LAN, sem colar token)

1. PC e celular na **mesma Wi‑Fi**, com Atena Sync aberto nos dois.
2. No **celular**: quando o PC aparecer, toque em **Linkar dispositivos**.
3. No **PC**: abra a GUI → **Sync → Pedidos** → **Aceitar**.
4. O celular passa a usar o token do PC. Jotter/Agenda locais já adotam o daemon.

Link manual: **Sync → Manual** (colar o mesmo token nos dois) ou
`PUT /v1/token` no loopback.

API (loopback, exceto `offer`/`complete`/`pull` na LAN):

| Rota | Papel |
| --- | --- |
| `GET /v1/pair/status` | peers + linkados + inbox + outgoing |
| `POST /v1/pair/request` | Linkar (envia offer ao peer) |
| `POST /v1/pair/accept` | Aceitar pedido |
| `POST /v1/pair/reject` | Recusar |
| `POST /v1/pair/offer` | peer→peer (LAN) |
| `POST /v1/pair/complete` | peer→peer com token compartilhado |
| `GET /v1/pair/pull?deviceId=` | requester busca aceite (se firewall bloquear push) |
| `GET /v1/sync-history` | amostras in-memory para o gráfico do Dashboard |
| `PUT /v1/token` | trocar token (só loopback) |

Caminho legado (opcional): `ATENA_SYNC_TOKEN=…` no install.

## Contrato local (apps → sync)

Contrato do **bus universal** (instances/markers/eventos/messaging): ver
[CONTRACT.md](CONTRACT.md). Abaixo, mapa rápido das rotas.

| Rota | Auth | Papel |
| --- | --- | --- |
| `GET /health` | não | daemon vivo |
| `GET /` | só loopback | página HTML de fallback |
| `GET /v1/status` | loopback livre; LAN com Bearer | mesmo conteúdo em JSON |
| `GET /v1/setup` | só loopback | token + URL |
| `GET /v1/sync-history` | loopback livre; LAN com Bearer | histórico curto de syncs |
| `PUT /v1/token` | só loopback | definir token compartilhado |
| `GET /api/v1/ping` | Bearer | ping |
| `POST /api/v1/sync` | Bearer | **Sync Adapter** push+pull jotter |
| `POST /api/v1/tools/agenda/sync` | Bearer | **Sync Adapter** agenda |
| `POST /api/v1/tools/agenda/timers/sync` | Bearer | **Sync Adapter** timers |
| `GET /v1/links` | Bearer | canais ranqueados |
| `GET /v1/peers` | Bearer | peers mDNS |
| `GET`/`PUT /v1/hub` | Bearer | fallback internet |
| `GET`/`PUT /v1/transports` | Bearer (PUT só loopback) | toggles de transporte |
| `POST`/`GET`/`DELETE /v1/instances…` | Bearer (escrita só loopback) | register / list / markers |
| `GET`/`POST /v1/discover` | Bearer | instances por marker/device |
| `GET /v1/devices` | Bearer | device local + peers |
| `GET /v1/events` | Bearer, só loopback | long-poll de eventos |
| `GET`/`POST`/`DELETE /v1/grants…` | Bearer, só loopback | permissões de messaging |
| `POST /v1/bus/send` `/broadcast` | Bearer, só loopback | envio opaco |
| `GET /v1/bus/inbox` `POST /ack` | Bearer, só loopback | subscribe/pull |
| `POST /v1/bus/deliver` | Bearer | entrega peer→peer na LAN |

## Variáveis

| Nome | Padrão | Para que serve |
| --- | --- | --- |
| `ATENA_SYNC_LOOPBACK_PORT` | `18765` | API local |
| `ATENA_SYNC_LAN_PORT` | `18766` | peers |
| `ATENA_SYNC_DATA_DIR` | `~/.local/share/atena-sync` | SQLite |
| `ATENA_SYNC_TOKEN` | gerado | pareamento |
| `ATENA_SYNC_HUB_URL` | vazio | fallback hub |
| `ATENA_SYNC_HUB_TOKEN` | vazio | token do hub |
| `ATENA_SYNC_DEVICE_NAME` | hostname | nome no mDNS |
| `ATENA_SYNC_DISABLE_MDNS` | off | desliga discovery |
| `ATENA_SYNC_TRANSPORTS` | `lan,hub_wifi` | bootstrap dos toggles |

## Android

O módulo [`android/`](android) empacota o mesmo papel como serviço em primeiro
plano (API loopback + LAN + toggles na MainActivity). Build e instalação:

```bash
cd atena-sync/android
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Teste LAN com o PC

1. PC e celular na **mesma Wi‑Fi**.
2. No PC, Atena Sync rodando; pegue o token:
   `curl -s http://127.0.0.1:18765/v1/setup`
3. Abra **Atena Sync** no celular → cole o token → **Aplicar token e reiniciar**.
4. Deixe LAN ligado; hub Wi‑Fi opcional.
5. Instale/abra o **Jotter** (ou Agenda) no celular — ele adota `127.0.0.1:18765`.
6. No PC abra a GUI (**Atena Sync**): em **Sync → Dispositivos** deve aparecer o celular;
   canal preferido `lan · …`.
7. Crie uma nota num lado → **Sincronizar agora** no outro.

## O que não entra nesta fase

Wi‑Fi Direct, Bluetooth, Docs, compartilhamento de tela, QR pairing, HLC.

## Licença

GNU GPL v3.0 — ver [`LICENSE`](../LICENSE) na raiz do monorepo.
