# Atena SDK

Núcleo compartilhado dos três métodos de sincronização do ecossistema Atena.
O daemon ([`atena-sync`](../atena-sync)), o servidor ([`atena-hub`](../atena-hub))
e os apps (Jotter, Agenda) usam **o mesmo artefato** em vez de reimplementar o
protocolo.

- Kotlin, JVM 17 (consumível por desktop 21 e Android `minSdk 26`)
- Ktor 3 (servidor e cliente) e kotlinx.serialization
- Publicado em `mavenLocal` durante o desenvolvimento:
  `com.openappslabs.atena:atena-sdk-{core,jvm,android}:0.2.0`

---

## Módulos

| Módulo | Artefato | O que traz |
| --- | --- | --- |
| `:core` | `atena-sdk-core` | Protocolo v1, modelos, `AppStreams`/`BlobBytes`, `FileStreamStore`, transportes, cliente HTTP, rotas de peer, replicação, `HubClient` e o motor |
| `:jvm` | `atena-sdk-jvm` | Descoberta mDNS (jmDNS) para desktop |
| `:android` | `atena-sdk-android` | Descoberta NSD, custo de rede (`ConnectivityManager`) e `AtenaSyncWaker` (acorda o daemon local antes de cada round) |

Os três métodos:

| Modo | Quem executa | Como o app usa |
| --- | --- | --- |
| `EMBEDDED` | o próprio app (`PeerServer` + descoberta) | `SyncMethods.embedded(...)` |
| `SERVICE` | o daemon Atena Sync | `SyncMethods.service(...)` |
| `HUB` | o servidor Atena Hub | `SyncMethods.hub(...)` |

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

### Um método

```kotlin
val method = SyncMethods.service(
    baseUrl = { "http://127.0.0.1:18765" },
    token = { settings.service.token },
    store = store
)
```

### Os três, combinados

```kotlin
val engine = AtenaSyncEngine(
    local = store,
    deviceId = settings.deviceId,
    methods = buildMap {
        if (SyncMode.EMBEDDED in settings.modes) {
            put(SyncMode.EMBEDDED, SyncMethods.embedded(peerSource, store, transports))
        }
        if (SyncMode.SERVICE in settings.modes) {
            put(SyncMode.SERVICE, SyncMethods.service({ settings.service.baseUrl }, { settings.service.token }, store))
        }
        if (SyncMode.HUB in settings.modes) {
            put(SyncMode.HUB, SyncMethods.hub({ settings.hub.baseUrl }, { settings.hub.token }, store))
        }
    }
)

engine.start()          // rodada periódica (30 s por padrão)
engine.syncNow()        // uma rodada manual
```

### Uma escrita do usuário

```kotlin
// Só o app chama isto, e só quando o dado realmente mudou.
engine.publish(
    appId = "com.openappslabs.jotter",
    atenaId = "atena_...",
    contract = "com.openappslabs.jotter/notes@1",
    data = json.encodeToJsonElement(NotesSnapshot.serializer(), snapshot)
)
```

`publish` é o **único** lugar que cria um `updatedAt` novo. Uma rodada de sync
nunca chama `publish`; ela só copia o relógio do vencedor
(`AppStreams.applyRemote`). É essa separação que impede o vaivém quando os três
métodos estão ligados.

### Servidor embedded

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
| `SyncMethod` | Um método reduzido a `converge()` |
| `AtenaSyncEngine` | Facade: estado, rodada periódica, `publish`/`remove` |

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
rotas de peer e a combinação dos três métodos **sem loop** (a segunda rodada com
os mesmos dados não muda nada).

---

## Limites

| Limite | Padrão |
| --- | --- |
| Snapshot | 8 MiB (`FileStreamStore`) |
| Blob | 256 MiB (`PeerServer`/rotas) |
| Orçamento de blobs | 500 MiB (`FileBlobStore`) |
| Intervalo do motor | 30 s (`AtenaSyncEngine`) |
| Streams por listagem | 500 (5.000 na replicação) |

---

## Licença

GNU GPL v3.0, a mesma do monorepo. Veja [`../LICENSE`](../LICENSE).
