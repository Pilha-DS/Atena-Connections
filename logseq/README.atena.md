# Logseq (Atena)

Fork do [Logseq](https://github.com/logseq/logseq) versionado no monorepo
**Atena**, como base do projeto de **gerenciamento de projetos**.

O código do upstream fica aqui inteiro, com build próprio, e é a referência para
as mudanças que fizermos. **Nesta primeira etapa não há mudança de
funcionalidade**: o app é o Logseq 2.x com as ferramentas nativas (tarefas,
propriedades, queries, views) e só o necessário para buildar, rodar e instalar
no Linux foi ajustado.

| Item | Valor |
| --- | --- |
| Upstream | [`logseq/logseq`](https://github.com/logseq/logseq) — branch `master` |
| Commit de origem | `76241a0` (22/11/2026) |
| Versão | 2.0.2 — **DB version, em beta** |
| Licença | GNU AGPL-3.0 (`LICENSE.md`, mantida do upstream) |

> A DB version está em beta e **perda de dados é possível**. Use um grafo de
> teste e backup automático antes de confiar dados reais
> ([aviso do upstream](https://github.com/logseq/docs/blob/master/db-version.md)).

## Requisitos

O CI do upstream fixa as versões; usar Node mais novo (26, por exemplo) não é
homologado.

| Ferramenta | Versão | Para quê |
| --- | --- | --- |
| Node.js | **24.x** (CI: 24) | pnpm, webpack, electron-builder |
| pnpm | 10.33.0 (`packageManager`, fixado pela toolchain) | dependências do app |
| JDK | 21 | Clojure/shadow-cljs |
| Clojure CLI | 1.12.4.1618 | compila o ClojureScript |
| babashka | 1.12.215 | tarefas `bb` (opcional) |
| OCaml + opam | qualquer recente | só o CLI do Logseq (opcional) |

O `scripts/toolchain.sh` instala Node/Clojure/babashka **sem root**, isolados em
`~/.local/opt/atena-logseq-toolchain`, para não mexer no Node do sistema:

```bash
./scripts/toolchain.sh          # instala o que falta
./scripts/toolchain.sh --check  # só confere
```

## Desenvolvimento

```bash
cd logseq
pnpm install
pnpm watch
```

O app web de desenvolvimento sobe em <http://localhost:18101> (a segunda porta,
18102, serve o mesmo diretório para o app mobile). O nREPL fica em **18701** e o
painel do shadow-cljs em 9630.

Portas fora das comuns (3001/3002/8701 do upstream) de propósito, para não
brigar com outros dev servers da máquina.

Para o app Electron de desenvolvimento:

```bash
pnpm install
cd static && pnpm install && cd ..
pnpm watch        # espere "Build Completed" para :app e :electron
pnpm dev-electron-app
```

## Release e instalação

```bash
cd logseq
./scripts/install.sh              # builda e instala em ~/.local/opt/atena-logseq
./scripts/install.sh --skip-build # instala o zip que já está em static/dist
./scripts/install.sh --check      # confere toolchain, artefato e instalação
./scripts/install.sh uninstall    # remove o app (preserva ~/.logseq)
```

O build cru é `pnpm release-electron`; os artefatos ficam em `static/dist`
(`Logseq-linux-x64-<versão>.zip` e `.AppImage`).

O que a instalação cria — e o que o `uninstall` remove:

| Caminho | O que é |
| --- | --- |
| `~/.local/opt/atena-logseq` | app desktop (zip do electron-builder descompactado) |
| `~/.local/bin/atena-logseq` | lançador |
| `~/.local/share/applications/atena-logseq.desktop` | entrada de menu (Office) |
| `~/.local/share/icons/hicolor/512x512/apps/atena-logseq.png` | ícone |

Dados do usuário ficam em `~/.logseq` (grafos) e `~/.config/Logseq`; nenhum
`uninstall` apaga isso.

## Estrutura

Resumo do que importa ao mexer; o mapa completo está em
[`CODEBASE_OVERVIEW.md`](CODEBASE_OVERVIEW.md) e em [`AGENTS.md`](AGENTS.md)
(regras do upstream, inclusive `AGENTS.md` por diretório).

```
src/main/frontend/     editor e UI (componentes, handlers, componentes/handler)
src/main/logseq/       API usada por plugins
src/electron/          app desktop
src/main/mobile/       app mobile
src/main/worker/       worker do banco
deps/graph-parser/     parser de grafo -> banco
deps/db-sync/          sync/worker SQLite
cli/                   CLI em OCaml (opam/dune)
resources/             package.json e electron-builder.yml do desktop
static/                saída gerada do build (não versionar)
```

## Configuração

| Variável | Padrão | Para quê |
| --- | --- | --- |
| `ENABLE_DB_SYNC_LOCAL` | vazio | `true` habilita o sync local ao rodar `pnpm watch` |
| `LOGSEQ_SHADOW_HTTPS` | `false` | shadow-cljs com HTTPS (mobile) |
| `ATENA_LOGSEQ_TOOLCHAIN` | `~/.local/opt/atena-logseq-toolchain` | onde a toolchain isolada vive |
| `DB_SYNC_PORT` | `8787` | porta do adapter Node do db-sync |
| `LOGSEQ_SENTRY_DSN` / `LOGSEQ_POSTHOG_TOKEN` | vazio | telemetria do upstream (desligada) |

## Problemas comuns

- **`sha256sum` do instalador do Clojure falha**: locale pt-BR faz o comando
  escrever `SUCESSO` em vez de `OK`. O `toolchain.sh` roda com `LC_ALL=C`.
- **Node 26**: o CI do upstream só homologa Node 24. Sintoma típico é build de
  módulo nativo (`better-sqlite3`, `keytar`) falhando.
- **`cli:release` / OCaml**: o CLI do Logseq é OCaml (dune + melange). Sem
  `opam`, o build grava um placeholder em `static/logseq-cli.js` e o desktop
  instala normalmente — só os recursos que chamam o CLI ficam indisponíveis.
  Para o CLI de verdade: instale `opam`, rode `pnpm cli:release` e refaça o build.
- **`Cannot find module 'electron-log'` no app instalado**: o pnpm do sistema
  pode cair numa versão nova e o electron-builder passa a empacotar as
  dependências do frontend em vez das do desktop. A toolchain fixa o pnpm 10.33.0
  e o `gulpfile.js` grava `static/pnpm-workspace.yaml` para o `static/` ser um
  workspace próprio.
- **Electron não abre**: o lançador e a entrada de menu usam `--no-sandbox`,
  como o instalador oficial do upstream faz para instalação por usuário.
- **`static/` some**: `pnpm release`/`release-electron` começam com `gulp clean`.

## Créditos

Todo o código deste diretório é do [Logseq](https://github.com/logseq/logseq) e
de seus contribuidores, sob GNU AGPL-3.0 — criadores, créditos e licença foram
mantidos. As mudanças do monorepo Atena são incrementais (portas de dev,
toolchain isolada, instalador e o build do CLI condicional) e estão descritas no
histórico do git.
