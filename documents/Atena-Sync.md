# Atena Sync — serviço compartilhado na LAN

O **Atena Sync** é o daemon que roda uma vez na máquina (ou no celular) e
sincroniza **todos** os apps Atena: Jotter, Agenda e o que vier depois. Em vez
de cada app abrir a própria descoberta e a própria conexão, eles falam com um
processo só — menos bateria, menos sockets, uma única configuração de
pareamento.

É o meio-termo entre o [Sync Embedded](Sync-Embedded%20.md) (dentro do app, sem
serviço) e o [Atena Hub](Atena-Hub.md) (servidor remoto).

---

## Como funciona

```
Jotter ─┐
Agenda ─┼──► Atena Sync (daemon) ──► LAN (mDNS/NSD + HTTP)
outros ─┘                         └► Hub (opcional, internet)
```

O daemon mantém uma réplica local dos streams universais e, a cada rodada,
troca snapshots com os peers descobertos. Ele **não é um servidor de registro**:
dois daemons que nunca se viram convergem trocando snapshots, pela mesma regra
de last‑write‑wins do Protocolo v1.

| Porta | Onde escuta | Para que serve |
| --- | --- | --- |
| `18765` | `127.0.0.1` | API local que os apps usam (`/v1/apps`) |
| `18766` | LAN | API que os outros aparelhos usam |

As portas são configuráveis e ficam fora das faixas comuns para não conflitar.

---

## Instalar (Linux)

```bash
cd atena-sync
./install.sh --check     # confere as dependências, não instala nada
./install.sh             # compila, instala em ~/.local, registra autostart
```

Remover preservando os dados:

```bash
./install.sh uninstall
./install.sh uninstall --purge   # apaga também config e banco
```

O `uninstall` nunca apaga o banco sem `--purge`. Rodar o `install.sh` duas
vezes não duplica autostart nem entrada de PATH.

## Android

O APK do daemon fica em `atena-sync/android`:

```bash
cd atena-sync/android
./gradlew :app:assembleDebug
```

O app sobe um serviço em primeiro plano com as mesmas portas lógicas e o mesmo
contrato. Em celulares agressivos (Oppo/ColorOS etc.), use
**Dashboard → Manter vivo**: o guia explica cada chave e abre a configuração
(notificações, bateria, inicialização automática, acesso a notificações), sem
root e sem reset.

---

## Configuração

Variáveis de ambiente do daemon (todas opcionais):

| Variável | Padrão | Para que serve |
| --- | --- | --- |
| `ATENA_SYNC_LOOPBACK_PORT` | `18765` | Porta local usada pelos apps |
| `ATENA_SYNC_LAN_PORT` | `18766` | Porta exposta na LAN |
| `ATENA_SYNC_DATA_DIR` | `~/.local/share/atena-sync` | Banco e blobs |
| `ATENA_SYNC_TOKEN` | gerado | Token de pareamento (o mesmo nos aparelhos) |
| `ATENA_SYNC_DEVICE_NAME` | hostname | Nome mostrado aos peers |
| `ATENA_SYNC_DEVICE_ID` | gerado | Id estável do aparelho |
| `ATENA_SYNC_DISABLE_MDNS` | `0` | `1` desliga a descoberta automática |
| `ATENA_SYNC_TRANSPORTS` | `lan,hub_wifi` | Trilhas habilitadas, separadas por vírgula |
| `ATENA_SYNC_HUB_URL` | vazio | Fallback opcional para o Hub |
| `ATENA_SYNC_HUB_TOKEN` | vazio | Token do Hub |
| `ATENA_SYNC_LEGACY_HUB` | `1` | `0` desliga a ponte legada para o Hub |
| `ATENA_SYNC_ALLOW_MOBILE_DATA` | `0` | `1` permite rotas celulares; padrão bloqueia |
| `ATENA_SYNC_ALLOW_METERED` | `0` | `1` permite rede marcada como medida pelo SO |
| `ATENA_SYNC_ALLOW_UNKNOWN` | `0` | `1` permite VPN/rotas sem classificação confiável |
| `ATENA_MAX_SNAPSHOT_KB` | `8192` | Teto de um snapshot de app |
| `ATENA_MAX_BLOB_MB` | `256` | Teto de um arquivo |

A política de rede padrão é Wi‑Fi/LAN apenas. Ela é aplicada pelo `NetworkGate`
do SDK antes de cada requisição e novamente no meio de transferências; loopback
do daemon e rotas LAN/AP são locais e não gastam dados móveis mesmo quando a
rota padrão do aparelho é celular.

> O token de pareamento é um segredo: ele autoriza leitura e escrita dos
> streams. Gere um por pessoa/rede e troque se um aparelho se perder.

---

## Pareamento

1. Suba o daemon (`./install.sh` ou o APK).
2. O token aparece no log da primeira execução (ou em `ATENA_SYNC_TOKEN`).
3. No app, informe o token e ligue o método **Atena Sync**.
4. O daemon anuncia `_atena-sync._tcp` por mDNS/NSD; os peers aparecem na tela
   de status.
5. Sem descoberta (Wi‑Fi isolado, VLAN, hotspot), use **peer manual**
   `host:porta` no app.

A descoberta sozinha não autoriza nada: toda requisição leva o token.

---

## Contrato que os apps usam

O daemon serve o mesmo `/v1/apps` do Protocolo v1 (o Hub serve em
`/api/v1/apps`):

| Rota | Método | Efeito |
| --- | --- | --- |
| `/v1/apps` | `GET` | Lista resumos dos streams |
| `/v1/apps/{appId}/{atenaId}` | `GET` | Lê o snapshot (com `ETag`/`304`) |
| `/v1/apps/{appId}/{atenaId}` | `POST` | Envia snapshot (`409` em conflito) |
| `/v1/apps/{appId}/{atenaId}` | `DELETE` | Tombstone (`?updatedAt=`) |
| `/v1/apps/{appId}/{atenaId}/blobs` | `GET/PUT` | Metadados e bytes dos arquivos |
| `/v1/apps/{appId}/{atenaId}/blobs/{nome}` | `GET/HEAD/DELETE` | Um arquivo |

Autenticação: `Authorization: Bearer <token>`.

---

## Nos apps

O seletor tem três interruptores. Ao ligar **Atena Sync**:

| Campo | Padrão | Observação |
| --- | --- | --- |
| Servidor | `http://127.0.0.1:18765` | No mesmo aparelho é o loopback |
| Token | o do daemon | O mesmo em todos os aparelhos |

Um app no mesmo celular/PC fala com `127.0.0.1`; outro aparelho fala com
`http://IP:18766`. O app decide pelo contexto — não é preciso reescrever URL.

---

## Notificações do celular para o PC

Além do clipboard, o daemon espelha **notificações do sistema** (display-only,
conteúdo completo). O sentido é **só do celular para o PC**: o que aparece no
celular vira popup no desktop; o PC não manda as notificações dele para o
celular.

| Direção | Captura | Exibição |
| --- | --- | --- |
| celular → PC | `NotificationListenerService` (acesso a notificações) | `notify-send` / D-Bus no desktop |
| PC → celular | desligada por padrão (`ATENA_SYNC_NOTIFICATIONS_CAPTURE=1` religa) | fora do escopo deste build |

Rotas: `/v1/notifications` (mesmo modelo de cursor do clipboard). Pause e
histórico ficam na aba **Notificações** da GUI. Sem o acesso a notificações no
Android, o celular não envia. O celular é só-envio: não puxa o histórico do PC.

> Se você viu notificações do PC chegando no celular, era o sentido antigo
> (PC → celular) ligado. Ele está desligado agora.

## Melhores práticas

- **Um daemon por máquina.** Dois disputam as portas; o instalador se recusa a
  duplicar.
- **Deixe o autostart ligado.** O valor do serviço é estar sempre disponível
  para todos os apps.
- **Nunca exponha a porta LAN na internet.** Ela é para a rede local; para
  fora, use o Hub com TLS.
- **Token diferente por casa/rede** e troca imediata quando um aparelho sai.
- **Combine com o Hub.** Sync na LAN (rápido e barato) + Hub como fallback
  remoto; a convergência cuida do resto.
- **Não force Embedded junto com o Sync no mesmo aparelho.** Pela fachada
  `AtenaSync` em `AUTO`, quando o serviço está disponível ele centraliza o fluxo
  e `EMBEDDED`/`HUB` direto não rodam; em `MANUAL`, cada método ligado abre sua
  própria descoberta e conexão e custa mais bateria.
- **Acompanhe o status.** A tela do daemon mostra pares, latência e a última
  sincronização de cada stream.

---

## Benefícios

- **Economia de bateria e CPU**: um processo, uma descoberta, uma conexão por
  peer — em vez de uma por app.
- **Configuração única**: pareamento e token valem para todos os apps.
- **Funciona offline da internet**: é LAN pura.
- **Convergência entre pares**: não precisa de servidor de registro.
- **Histórico e status centralizados** por stream.
- **Custo operacional zero**: é só um processo local.

## Malefícios

- **Depende de o serviço estar de pé.** Sem daemon, esse método não sincroniza.
- **Só alcança a LAN** (ou o AP privado do daemon). Redes isoladas/NAT exigem
  peer manual ou o Hub.
- **Mais uma peça para instalar/manter** no desktop e no Android.
- **Superfície local**: quem tem o token na rede lê e escreve os streams.
- **Dois daemons na mesma máquina quebram** (conflito de porta) e confundem a
  descoberta.
- **No Android**, o serviço em primeiro plano consome notificação e bateria
  (menos que N apps, mas não zero).

---

## Seleção de transporte por peso

O transporte deixou de ser "o primeiro que diz que pode". Cada peer recebe uma
pontuação por método e vence o maior, com regras de estabilidade para não ficar
trocando de lane a cada rodada.

### Taxonomia (rede → modo)

A UI e a API apresentam os transportes em dois níveis, para o usuário saber
qual rede e qual modo estão em uso:

- **LAN**: P2P próprio do Sync (`sync_p2p_lan`) e Cliente/Servidor (`lan`);
- **AP**: P2P próprio do Sync (`sync_p2p_ap`), Cliente/Servidor · hospedar
  (`ap_host`) e Cliente/Servidor · conectar (`ap_join`);
- **Internet**: P2P (`p2p_remote`), Cliente/Servidor (não disponível) e HUB
  Wi‑Fi / dados móveis (`hub_wifi`, `hub_cellular`);
- **Wi‑Fi Direct**: P2P (`wifi_direct`, não implementado);
- **Bluetooth**: P2P (`bluetooth`, não implementado).

Os métodos P2P embarcados no SDK (`p2p_lan`, `p2p_ap_pc_host`,
`p2p_ap_phone_host`) pertencem aos apps e não são expostos pelo catálogo nem
pelo `methods[]` do Sync. Cada `TransportDto` de `GET /v1/transports` e
`GET /v1/status` traz `medium`, `role`, `mediumLabel`, `roleLabel` e `label`;
`GET /v1/transports` também retorna `methods[]` com a mesma hierarquia por
lane.

### Tabela de pesos (padrão de fábrica)

`base / ifWifi / ifCellular / ifFast / losesWifi`. Bônus `ifFast` só entra com
medição real dentro do TTL (120 s); sem medição, o método não ganha o bônus.

| Método | base | wifi | celular | rápido | perde wifi |
| --- | --- | --- | --- | --- | --- |
| `p2p_lan` | 1.0 | 0.2 | — | 0.4 | -0.1 |
| `p2p_ap_phone_host` | 0.9 | 0.2 | — | 0.4 | -0.1 |
| `p2p_ap_pc_host` | 0.4 | 0.1 | -0.2 | 0.2 | -0.1 |
| `client_lan` | 0.5 | 0.2 | — | 0.4 | -0.1 |
| `client_ap_pc_host` | 0.4 | 0.1 | -0.1 | 0.2 | -0.1 |
| `client_ap_phone_host` | 0.6 | 0.2 | — | 0.4 | -0.1 |
| `sync_p2p_lan` | 0.9 | 0.2 | — | 0.4 | -0.1 |
| `sync_p2p_ap_pc_host` | 0.8 | 0.2 | — | 0.4 | -0.1 |
| `sync_p2p_ap_phone_host` | 0.5 | 0.1 | -0.1 | 0.2 | -0.1 |
| `p2p_remote` | 0.8 | 0.3 | **-0.5** | 0.4 | -0.1 |
| `hub` | 0.7 | 0.3 | -0.4 | 0.4 | -0.1 |
| `wifi_direct` | 0.3 | — | — | 0.3 | -0.1 |
| `bluetooth` | 0.5 | — | — | 0.3 | -0.1 |

Wi‑Fi Direct e Bluetooth estão na tabela, mas sempre `not_implemented`: pesam,
nunca são escolhidos.

### Estabilidade

`histerese 0.15`, `permanência mínima 15 s`, `cooldown 10 s`, `penalidade por
falha 0.25` (até 0.75), `backoff 5 s → 120 s`, `TTL da métrica 120 s`,
`limiar de "rápido" 30 MiB/s`.

- Troca imediata quando o lane atual fica inelegível (ex.: entrou em celular e
  `p2p_remote` é proibido ali) ou perde a interface.
- Uma falha não promove o próximo da fila na hora: marca penalidade e respeita o
  cooldown, o que evita "pingue-pongue" entre caminhos ruins.
- O estado do seletor é persistido (`meta` no banco) e sobrevive a restart.

### API do daemon

| Rota | Método | O que faz |
| --- | --- | --- |
| `/v1/transports` | GET | estado ligado/desligado por método e disponibilidade |
| `/v1/transports` | PUT | liga/desliga métodos (`{"clientLan":true,…}`) |
| `/v1/transports/weights` | GET | tabela de pesos e parâmetros de estabilidade em uso |
| `/v1/transports/weights` | PUT | substitui a tabela em runtime (`{"p2pLan":{…}}`), sem reiniciar |
| `/v1/transports/plan` | GET | escolha por peer: escolhido, candidatos, pontuação, bloqueios, interface, velocidade e latência |
| `/v1/transports/history` | GET | trocas recentes de lane por peer |

As rotas de escrita só respondem em loopback, como no `/v1/transports` já
existente.

### Dados móveis e transferências pesadas

- A política padrão é Wi‑Fi/LAN apenas; celular, rede medida e VPN/desconhecida
  são bloqueados salvo opt-in explícito (`ATENA_SYNC_ALLOW_*` ou
  `NetworkPolicy`).
- Hub por celular espera no mínimo **20 s** entre rodadas, só roda com
  pendência e agrupa o que chegou no intervalo.
- `p2p_remote` é proibido quando o caminho usa dados móveis.
- Conteúdo pesado (blob acima de 256 KiB, imagem de clipboard) bloqueado vai
  para `pending_transfers` no SQLite com `opId` único, e drena quando um lane
  permitido vence. O `opId` deduplica o envio.
- P2P local nunca é bloqueado só porque o celular tem dados ativos.

### AP nos dois sentidos e relay

- `AP_HOST` = nós criamos o AP (celular → PC, `LocalOnlyHotspot`; PC → celular,
  `nmcli` com AP+STA). `AP_CLIENT` = entramos no hotspot do outro.
- Criar AP é opt-in: só quando o ganho passa a histerese e "permitir AP
  automático" está ligado.
- Sem caminho direto na internet, o **relay do Hub** é a garantia; o direto é
  otimização. Frames de relay têm teto de 256 KiB, fila de 500 e TTL de até
  300 s.

---

## Diagnóstico

| Sintoma | Causa provável | O que fazer |
| --- | --- | --- |
| app não vê o daemon | mDNS/NSD bloqueado | use peer manual `host:porta` |
| `401` no app | token diferente | iguale o token no app e no daemon |
| peer aparece e some | Wi‑Fi dormindo / VLAN | fixe o peer manual ou desligue economia |
| porta ocupada na subida | outro daemon rodando | `./install.sh uninstall` no antigo |
| sync não anda, daemon ok | relógio do aparelho errado | ajuste data/hora; o LWW depende dele |
| `413` | snapshot grande | aumente `ATENA_MAX_SNAPSHOT_KB` |
| "Sem rota" na UI | todos os lanes bloqueados | veja `/v1/transports/plan` e o motivo em `blockers` |
| sync não sobe de lane | histerese/cooldown segurando | veja `/v1/transports/history` e `/v1/transports/weights` |
| tudo cai no Hub | AP/direto indisponível | confira AP automático e a ferramenta `nmcli` |

---

## Ver também

- [PROTOCOL.md](../PROTOCOL.md) — contrato e regra antiloop.
- [Atena Hub](Atena-Hub.md) — o caminho remoto.
- [Sync Embedded](Sync-Embedded%20.md) — o motor dentro de cada app.
