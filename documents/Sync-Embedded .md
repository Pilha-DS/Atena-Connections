# Sync Embedded — o motor dentro do app

No modo **Embedded** o próprio app carrega o motor de sincronização do
[`atena-sdk`](../atena-sdk): ele abre um servidor HTTP mínimo, anuncia-se na LAN
e replica os streams diretamente com os outros aparelhos. Não precisa do
[Atena Sync](Atena-Sync.md) instalado nem do [Atena Hub](Atena-Hub.md) no ar.

É o método de **custo operacional zero**: nenhum serviço a manter, nenhuma
infraestrutura, nenhuma conta.

---

## Como funciona

```
Jotter (embedded)  ◄── mDNS/NSD + HTTP /v1/apps ──►  Jotter (embedded)
Agenda (embedded)  ◄── mDNS/NSD + HTTP /v1/apps ──►  Agenda (embedded)
```

- O app sobe um `PeerServer` em uma porta própria (cada app escolhe a sua para
  não conflitar com os outros).
- A descoberta é NSD no Android e mDNS no desktop (`atena-sdk-android` e
  `atena-sdk-jvm`).
- O contrato é o mesmo `/v1/apps` do Protocolo v1; o transporte é HTTP na LAN.
- O token de pareamento do app é a autorização inteira.

O núcleo é o **mesmo código** do daemon: `AppStreams`, `StreamConvergence`,
`AppReplication` e as rotas de peer vêm de `atena-sdk-core`. Não existe uma
segunda implementação para divergir.

---

## Onde ficam os dados

Cada app guarda a réplica onde já guarda os dados dele:

| App | Armazenamento Embedded |
| --- | --- |
| Jotter Android/Linux | arquivo JSON no diretório privado do app (`FileStreamStore`) |
| Agenda Android/Linux | arquivo JSON no diretório privado do app (`FileStreamStore`) |

Não há migração do banco de negócio: o snapshot é um arquivo à parte, escrito
de forma atômica. Se o arquivo sumir, o app recria a partir do estado atual na
próxima edição (ou puxa de um peer).

Layout:

```
<dados-do-app>/atena/streams/<app_id>/<atena_id>.json
<dados-do-app>/atena/blobs/<sha256>
```

---

## Como ligar

No seletor de métodos do app, ligue **Embedded**. Campos:

| Campo | Padrão | Observação |
| --- | --- | --- |
| Porta | específica do app | Cada app usa a sua; não repita entre apps |
| Token de pareamento | gerado | O mesmo nos aparelhos que devem se ver |
| Peers manuais | vazio | `host:porta` para redes sem mDNS/NSD |

Passos:

1. Ligue o interruptor **Embedded** nos dois aparelhos.
2. Gere/copie o token de pareamento para os dois (ou use o QR/exibição do app).
3. Espere a descoberta; confira a lista de peers.
4. Edite algo: o app cria um `updatedAt` novo e replica na hora.

Sem descoberta (Wi‑Fi de hotel, VLAN, hotspot isolado), adicione o peer manual
`192.168.0.12:18767` nos dois lados.

---

## O que é sincronizado

O app define o `contract`; o SDK só transporta:

| App | `app_id` | `contract` |
| --- | --- | --- |
| Jotter | `com.openappslabs.jotter` | `com.openappslabs.jotter/notes@1` |
| Agenda | `com.openappslabs.agenda` | `com.openappslabs.agenda/events@1` |
| Agenda | `com.openappslabs.agenda` | `com.openappslabs.agenda/timers@1` |

O merge do conteúdo é do app: ele aplica o snapshot nas próprias linhas, com
last‑write‑wins por `lastUpdated` e tombstones. O SDK não interpreta o `data`.

---

## A regra que evita loop

`updatedAt` é o **relógio de escrita do app**, nunca o do sync.

- Uma edição do usuário cria um `updatedAt` novo (`max(agora, anterior + 1)`).
- Um pull **copia** o `updatedAt` do vencedor e **não** agenda push.
- Duas rodadas seguidas com os mesmos dados não mudam nada na segunda.

Por isso Embedded + Sync + Hub podem ficar ligados ao mesmo tempo sem o
vaivém de updates. A fachada `AtenaSync` ainda evita trabalho redundante: em
`AUTO`, quando o `SERVICE` está disponível, só ele roda; `EMBEDDED` e `HUB`
direto entram como fallback. Em `MANUAL`, valem os métodos permitidos na ordem
configurada. O ciclo é orientado a eventos (mudança local, peer, rede, pedido
manual) com debounce, estados `STOPPED`/`STANDBY`/`ACTIVE`/`WAITING` e backoff —
sem loop de polling de alta frequência. Um round embedded sem nenhum peer
alcançado não confirma a outbox durável; a mudança continua `ACCEPTED` até um
destino real confirmar.

---

## Limites

| Limite | Padrão no SDK | Como mudar |
| --- | --- | --- |
| Tamanho de um snapshot | 8 MiB | `FileStreamStore(root, maxSnapshotBytes)` |
| Tamanho de um arquivo (blob) | 256 MiB | `PeerRoutes(..., maxBlobBytes)` |
| Orçamento de blobs em disco | 500 MiB | `FileBlobStore(root, maxTotalBytes)` |
| Debounce de eventos | 250 ms | `RuntimeConfig.requestDebounceMs` |
| Retorno a `STANDBY` | 1,5 s | `RuntimeConfig.idleReturnMs` |
| Reconciliação leve | 60 s em `STANDBY` (0 desliga) | `RuntimeConfig.reconcileIntervalMs` |
| Backoff de espera/falha | 5 s → 120 s | `RuntimeConfig.backoffBaseMs`/`backoffCapMs` |
| Fila durável | `delivery.json` no diretório do app | `DeliveryJournal(path)` |

Para arquivos grandes (áudio, imagem), o correto é um blob referenciado pelo
snapshot, não inflar o JSON.

---

## Melhores práticas

- **Um app, uma porta.** Fixe a porta por app (ex.: Jotter `18767`, Agenda
  `18768`) e documente no app.
- **Token por rede.** Gere um token por casa/grupo e troque quando um aparelho
  sair.
- **Não desligue o app no meio de uma rodada.** O `PeerServer` vive no processo;
  se o app fecha, ele para de servir (o próximo ciclo retoma).
- **Prefira o daemon quando há muitos apps.** Cada app Embedded abre a própria
  descoberta e conexão; três apps ligados ao mesmo tempo gastam mais que um
  daemon.
- **Combine com o Hub** para o caso remoto; o Embedded cobre a LAN de graça.
- **Monitore o relógio do aparelho.** O LWW depende de data/hora correta.
- **Não exponha a porta na internet.** É LAN; para fora, use o Hub com TLS.

---

## Benefícios

- **Custo zero**: sem servidor, sem conta, sem daemon.
- **Autonomia**: funciona com a internet desligada.
- **Um binário só**: o motor vem dentro do app.
- **Privacidade**: os dados não passam por terceiros; vão direto entre
  aparelhos na LAN.
- **Mesmo núcleo do daemon**: menos divergência, menos bug em dobro.
- **Sem instalação extra** no desktop nem no Android.

## Malefícios

- **Custo por app**: cada app ligado mantém descoberta e servidor próprios —
  mais bateria e mais sockets que o daemon compartilhado.
- **Só funciona com o app aberto** (ou em segundo plano ativo). Sem processo,
  não há servidor para receber.
- **Só alcança a LAN.** NAT, VLAN, Wi‑Fi isolado e 4G exigem peer manual ou o
  Hub.
- **Descoberta pode ser bloqueada** em redes corporativas/hotel.
- **Duplicação de portas** se dois apps escolherem a mesma; é configuração do
  app.
- **Sem histórico central**: o que aconteceu fica no status de cada app.
- **Escala ruim**: muitos aparelhos e muitos streams tornam cada rodada mais
  cara do que no daemon.

---

## Diagnóstico

| Sintoma | Causa provável | O que fazer |
| --- | --- | --- |
| nenhum peer aparece | mDNS/NSD bloqueado | adicione peer manual `host:porta` |
| `401` entre aparelhos | tokens diferentes | iguale o token de pareamento |
| porta em uso | outro app na mesma porta | mude a porta do app |
| sync só com o app aberto | comportamento normal | é a limitação do modo |
| dados divergem | relógio errado em um aparelho | ajuste data/hora |
| `413` | snapshot grande | aumente o limite ou use blob |
| dois apps não convergem | contratos diferentes | confira `app_id` e `contract` |

---

## Ver também

- [`atena-sdk`](../atena-sdk/README.md) — API do motor e dos módulos.
- [PROTOCOL.md](../PROTOCOL.md) — contrato, regra antiloop e erros.
- [Atena Sync](Atena-Sync.md) — o daemon compartilhado.
- [Atena Hub](Atena-Hub.md) — o caminho remoto.
