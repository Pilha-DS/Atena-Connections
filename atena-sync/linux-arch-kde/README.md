# Atena Sync — GUI (Linux / KDE)

Console desktop Compose para o daemon Atena Sync. Fala só com
`http://127.0.0.1:18765` (loopback).

## Menus

- **Dashboard** — resumo + gráfico de syncs (histórico in-memory do daemon)
- **Sync** — dispositivos linkados, pedidos Aceitar/Recusar, token manual, transportes
- **Apps** — apps que sincronizaram + streams

## Build / instalar

Use o instalador do daemon (também empacota esta GUI):

```bash
cd ..
./install.sh
```

Só a GUI:

```bash
./gradlew :app:createDistributable
# saída: app/build/compose/binaries/main/app/atena-sync-ui/
```

## Requisitos

- JDK 21+
- Daemon Atena Sync rodando na porta 18765
