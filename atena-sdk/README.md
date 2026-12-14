# Atena SDK

Núcleo compartilhado dos três métodos de sincronização do ecossistema Atena.
O daemon ([`atena-sync`](../atena-sync)), o servidor ([`atena-hub`](../atena-hub))
e os apps (Jotter, Agenda) usam **o mesmo artefato** em vez de reimplementar o
protocolo.

O ponto de integração dos apps é a fachada única **`AtenaSync`**: o app declara
os streams, a política de rede e os métodos permitidos; o SDK cuida de seleção
AUTO/MANUAL, transportes, servidor embedded, descoberta, fila durável,
coordenação orientada a eventos e estados `STOPPED`/`STANDBY`/`ACTIVE`/`WAITING`.

- Kotlin, JVM 17 (consumível por desktop 21 e Android `minSdk 26`)
- Ktor 3 (servidor e cliente) e kotlinx.serialization
- Publicado em `mavenLocal` durante o desenvolvimento:
  `com.openappslabs.atena:atena-sdk-{core,jvm,android}:0.2.0`

---

## Módulos

| Módulo | Artefato | O que traz |
| --- | --- | --- |
| `:core` | `atena-sdk-core` | Protocolo v1, modelos, `AppStreams`/`BlobBytes`, `FileStreamStore`, transportes, cliente HTTP, rotas de peer, replicação, `HubClient`, política de rede, fila durável, coordenação por eventos e `AtenaSync` |
| `:jvm` | `atena-sdk-jvm` | Descoberta mDNS (jmDNS) e `JvmNetworkFacts` para desktop |
| `:android` | `atena-sdk-android` | Descoberta NSD, `AndroidNetworkFacts` (`ConnectivityManager`) e `AtenaSyncWaker` (acorda o daemon local quando necessário) |

Os três métodos:

| Modo | Quem executa | Como o app usa |
| --- | --- | --- |
| `EMBEDDED` | o próprio app (`PeerServer` + descoberta) | `enabledModes` + `EmbeddedBinding`; o SDK abre e encerra o servidor |
| `SERVICE` | o daemon Atena Sync | `serviceBaseUrl` + `serviceToken`; preferido no `AUTO` |
| `HUB` | o servidor Atena Hub | `hubBaseUrl` + `hubToken`; fallback direto |

---

## Build e publicação

```bash
cd atena-sdk
./gradlew build
./gradlew publishToMavenLocal
```

Depois, nos consumidores, basta `mavenLocal()` nos repositórios e a dependência:

```kotlin
implementation("com.openappslabs.atena:atena-sdk-core:0.2.0")
// desktop:
implementation("com.openappslabs.atena:atena-sdk-jvm:0.2.0")
// Android:
implementation("com.openappslabs.atena:atena-sdk-android:0.2.0")
```

O módulo `:android` exige o Android SDK (API 35) e um `local.properties` com
`sdk.dir`. Os módulos `:core` e `:jvm` compilam só com JDK.

---

## Uso

### Replica local

```kotlin
val store = FileStreamStore(root = appDir.resolve("atena"))
val blobs = FileBlobStore(appDir.resolve("atena"))
```

`FileStreamStore` é o armazenamento do modo Embedded: um JSON por stream,
escrita atômica, sem banco e sem migração. O daemon e o Hub mantêm suas
implementações SQLite por trás da mesma interface `AppStreams`.

### Fachada única: `AtenaSync`

```kotlin
val sync = AtenaSync(
    config = AtenaSyncConfig(
        appId = "com.openappslabs.jotter",
        deviceId = settings.deviceId,
        deviceName = settings.deviceName,
        selectionPolicy = SelectionPolicy.AUTO,
        enabledModes = setOf(SyncMode.SERVICE, SyncMode.EMBEDDED, SyncMode.HUB),
        manualOrder = listOf(SyncMode.SERVICE, SyncMode.EMBEDDED, SyncMode.HUB),
        // Wi-Fi/LAN apenas por padrão; dados móveis exigem opt-in explícito.
        networkPolicy = NetworkPolicy.WIFI_ONLY,
        runtime = RuntimeConfig(),
        serviceBaseUrl = "http://127.0.0.1:18765",
        serviceToken = settings.serviceToken,
        hubBaseUrl = settings.hubBaseUrl,
        hubToken = settings.hubToken,
        streams = setOf(StreamKey("com.openappslabs.jotter", "atena_..."))
    ),
    baseStore = FileStreamStore(appDir.resolve("atena")),
    networkFacts = JvmNetworkFacts(), // AndroidNetworkFacts(context) no celular
    embeddedBinding = EmbeddedBinding(
        port = 18767,
        token = settings.embeddedToken,
        deviceName = settings.deviceName,
        blobs = FileBlobStore(appDir.resolve("atena")),
        discovery = { deviceId, deviceName, port, registry ->
            JmDnsPeerDiscovery(deviceId, deviceName, port, registry)
        }
    ),
    journal = DeliveryJournal(appDir.resolve("atena/delivery.json"))
)

sync.registerStream(atenaId = "atena_...") { snapshot ->
    // aplica o snapshot no banco de negócio; idempotente
}
sync.start()
```

**Seleção de método.** `AUTO` prioriza o `SERVICE` (ping local, não a saúde dos
saltos remotos) e, quando ele está disponível, suprime `EMBEDDED` e `HUB` para
não repetir trabalho. Sem serviço, cai para `EMBEDDED` e depois `HUB` conforme
disponibilidade, política de rede e backoff. `MANUAL` segue `manualOrder`, sem
deixar de impor autorização e política de rede. O seletor reutiliza as mesmas
regras de estabilidade do seletor de transporte (histerese, dwell, cooldown e
backoff exponencial).

**Rede.** `NetworkGate` avalia `NetworkFacts` antes de cada requisição e no meio
de uma transferência. O padrão `NetworkPolicy.WIFI_ONLY` bloqueia celular,
redes medidas, VPN/desconhecidas; rotas locais (loopback do daemon, LAN/AP)
continuam valendo mesmo quando a rota padrão é móvel. Use
`NetworkPolicy(allowMobileData = true, allowMetered = true, ...)` só quando o
usuário pedir.

**Ciclo de vida e eventos.** Não há polling de alta frequência: mudanças locais,
eventos de peer, rede e pedidos manuais são unificados e debounced pelo
`EventDrivenCoordinator`. Estados: `STOPPED` (parado), `STANDBY` (disponível,
sem processar), `ACTIVE` (rodada em andamento), `WAITING` (bloqueado por rede ou
falha, com retry por backoff). `sync.state` e `sync.status` expõem o estado para
a UI/diagnóstico.

### Uma escrita do usuário

```kotlin
// Só o app chama isto, e só quando o dado realmente mudou.
sync.publish(
    atenaId = "atena_...",
    contract = "com.openappslabs.jotter/notes@1",
    data = json.encodeToJsonElement(NotesSnapshot.serializer(), snapshot)
)

// Remoção vira tombstone com relógio monotônico.
sync.remove(atenaId = "atena_...")

// Rodada imediata (o debounce de eventos não atrasa o pedido manual).
val result = sync.syncNow()
```

`publish` é o **único** lugar que cria um `updatedAt` novo. Uma rodada de sync
nunca chama `publish`; ela só copia o relógio do vencedor
(`AppStreams.applyRemote`). A fila `DeliveryJournal` persiste a mudança como
`ACCEPTED` e só a marca `DELIVERED` após confirmação de um destino alcançado —
um round embedded sem peers não limpa a outbox.

### Baixo nível

Quando o app precisa de um método isolado (testes ou telas de diagnóstico), os
contratos continuam públicos: `SyncMethods.service/embedded/hub`, `AppReplication`,
`StreamConvergence`, `PeerServer`, `TransportSelector`. `AtenaSyncEngine` segue
disponível como motor legado de baixo nível, mas novos apps devem usar
`AtenaSync`.

### Servidor embedded

Na fachada `AtenaSync`, o `EmbeddedBinding` cria e encerra o `PeerServer` e a
descoberta conforme a seleção. Para uso direto/diagnóstico, o servidor é:

```kotlin
val server = PeerServer(
    port = 18767,                 // uma porta por app
    store = store,
    blobs = blobs,
    tokenValidator = { it == settings.embedded.pairingToken },
    deviceId = settings.deviceId,
    deviceName = settings.deviceName
)
server.start()
```

E a descoberta:

```kotlin
// Android
val discovery = NsdPeerDiscovery(context, deviceId, deviceName, server.actualPort, registry)
// Desktop
val discovery = JmDnsPeerDiscovery(deviceId, deviceName, server.actualPort, registry)
discovery.start()
```

`registry` é um `PeerRegistry`; os transportes usam
`RemoteAppTransport(id, AppStreamClient(), token) { true }`.

### Hub

```kotlin
val hub = HubClient("https://notas.exemplo.com")
when (val result = hub.login(username, password, label = deviceName)) {
    is AuthResult.Success -> saveToken(result.auth.token)
    is AuthResult.Failure -> showError(result.message)
}
```

---

## Seleção de transporte

`selection` é o núcleo de decisão compartilhado por daemon e apps: tabela de
pesos por método, fatos por interface, pontuação pura e um seletor com estado
por peer. Quem replica conteúdo só informa os candidatos e o resultado de cada
tentativa; a escolha do lane fica aqui.

`TransportMethod` também carrega a taxonomia para a UI: `medium`
(`TransportMedium`: `LAN`, `AP`, `INTERNET`, `WIFI_DIRECT`, `BLUETOOTH`) e
`role` (`TransportRole`: `P2P`, `CLIENT_SERVER`, `HUB`), além de `displayLabel`
e da função `transportLabel(id)` para transformar um lane em texto legível
(`transportLabel("client_lan") == "LAN · Cliente/Servidor"`).

```kotlin
val selector = TransportSelector(weights = { TransportWeights() })
val plan = selector.plan(
    deviceId = peerId,
    candidates = listOf(
        TransportCandidate(TransportMethod.P2P_LAN, TransportFacts(usesWifi = true)),
        TransportCandidate(TransportMethod.HUB, TransportFacts(usesCellular = true))
    )
)
// plan.selected == "p2p_lan"; plan.candidates traz a pontuação decomposta
selector.reportSuccess(peerId, TransportMethod.P2P_LAN)
// em falha: selector.reportFailure(peerId, TransportMethod.P2P_LAN)
```

Regras embutidas: histerese de 0.15, permanência mínima de 15 s, cooldown de
10 s, penalidade crescente por falha, backoff 5 s → 120 s, bônus de velocidade
só com medição dentro de 120 s. A tabela padrão e os limites estão em
[Atena Sync](../documents/Atena-Sync.md#seleção-de-transporte-por-peso).

---

## Contratos

| Peça | Papel |
| --- | --- |
| `AppStreams` | Réplica local: `list/read/etag/push/delete/applyRemote` + metadados de blob |
| `BlobBytes` | Bytes endereçados por SHA‑256 |
| `AppTransport` | As 4 chamadas de um peer (`available/list/pull/push`) |
| `PeerSource` | De onde vêm os peers (descoberta, manual, combinada) |
| `SyncMethod` | Um método reduzido a `converge()` + `reachedDestination` |
| `AtenaSync` | **Fachada pública**: config, streams, ciclo de vida, estado, `publish`/`remove`/`syncNow` |
| `NetworkPolicy`/`NetworkGate` | Política Wi-Fi/LAN por padrão, avaliada antes e durante transferências |
| `EventDrivenCoordinator` | Debounce de eventos, estados `STOPPED`/`STANDBY`/`ACTIVE`/`WAITING`, backoff e reconciliação leve |
| `DeliveryJournal` | Fila durável local (`ACCEPTED`/`WAITING`/`DELIVERED`) com ACK por destino |
| `SyncMethodSelector` | Seleção AUTO/MANUAL com histerese/dwell/cooldown/backoff |
| `AtenaSyncEngine` | Motor legado de baixo nível mantido para compatibilidade |

A regra de convergência é uma só (`streamWins`): relógio do app maior vence;
empate vai para o `originDeviceId` lexicograficamente maior. Ela é total e
determinística, então dois replicas chegam ao mesmo vencedor sem combinar nada.

---

## Testes

```bash
cd atena-sdk
./gradlew :core:test
```

Cobrem revisão/ETag/tombstone, LWW e desempate, replicação entre dois stores,
rotas de peer, seleção AUTO/MANUAL com fallback e backoff, política de rede
(Wi-Fi, celular, medida, VPN, desconhecida e bloqueio de requisições), fachada
`AtenaSync` sobre HTTP real (SERVICE, HUB, EMBEDDED, fallback, tombstone),
fila durável após restart, coordenação por eventos (burst → uma rodada, idle sem
polling, `WAITING` com retry) e a combinação dos três métodos **sem loop**.

Medição de folga do coordenador (`PerformanceMetricsTest`): um burst de 1.000
eventos colapsa em 1 rodada após o debounce de 250 ms; em 1 s de `STANDBY` o
número de rodadas extras é 0 e o tempo de CPU observado é ~0 ms.

---

## Limites

| Limite | Padrão |
| --- | --- |
| Snapshot | 8 MiB (`FileStreamStore`) |
| Blob | 256 MiB (`PeerServer`/rotas) |
| Orçamento de blobs | 500 MiB (`FileBlobStore`) |
| Debounce de eventos | 250 ms (`RuntimeConfig.requestDebounceMs`) |
| Retorno a `STANDBY` | 1,5 s (`RuntimeConfig.idleReturnMs`) |
| Reconciliação leve | 60 s em `STANDBY`, 0 desliga (`RuntimeConfig.reconcileIntervalMs`) |
| Backoff de falha/espera | 5 s → 120 s (`RuntimeConfig.backoffBaseMs`/`backoffCapMs`) |
| Streams por listagem | 500 (5.000 na replicação) |

---

## Licença

GNU GPL v3.0, a mesma do monorepo. Veja [`../LICENSE`](../LICENSE).
