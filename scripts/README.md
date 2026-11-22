# scripts

Ferramentas que cruzam os projetos do monorepo. Não criam dependência de build
entre eles: só orquestram comandos que cada projeto já sabe rodar.

| Script | Para quê |
| --- | --- |
| `install-kde-arch.sh` | instala tudo no Arch + KDE Plasma 6 (sync, apps, widgets, deps, hub) |
| `android-release.sh` | builda APKs de release assinados com o cofre persistente |

## `install-kde-arch.sh`

Porta de entrada do monorepo numa máquina Arch Linux com KDE Plasma 6.

```bash
./scripts/install-kde-arch.sh              # sync + notas + agenda + docs + @Search + Logseq
./scripts/install-kde-arch.sh --hub        # + Atena Hub (docker compose)
./scripts/install-kde-arch.sh --check      # confere ambiente e estado, não altera nada
./scripts/install-kde-arch.sh --only sync,notes
./scripts/install-kde-arch.sh --only logseq
./scripts/install-kde-arch.sh --uninstall  # remove (preserva dados)
```

| Etapa | O que faz |
| --- | --- |
| ambiente | exige Arch (ou `--force`) e detecta Plasma 6 |
| dependências | `pacman -S --needed` só do que falta (`PACMAN_PKGS`) |
| configuração | cria `~/.local/state/atena`, põe `~/.local/bin` no PATH via `~/.config/environment.d` |
| sync | chama `atena-sync/install.sh` (daemon LAN em `127.0.0.1:18765`) |
| apps | chama o `install.sh` de `jotter/linux-arch-kde`, `agenda/linux-arch-kde`, `docs/` e o `build-and-install.sh` do `@Search` (compila o fork) |
| logseq | chama `logseq/scripts/install.sh`: compila o release (cljs + Electron) e instala em `~/.local/opt/atena-logseq` |
| widgets | `kpackagetool6` registra os applets — aparecem em "Adicionar widgets", **nada entra no painel** |
| hub | opcional: `docker compose up -d --build` + espera o `/health` (fallback internet) |
| verificação | confere cada arquivo instalado e cada widget registrado |

Detalhes que valem saber:

- **O build fica com cada projeto.** O script não repete `gradlew` nem cópia de
  arquivo; ele chama o instalador do projeto, que é a fonte de verdade.
- **Root só onde é inevitável:** `pacman`, e as pendências opcionais de
  `modprobe uinput` / `setcap` / grupo `docker`, listadas no fim para você rodar.
- **Widget ≠ applet.** `kde/` guarda também kwin scripts (o do Notes tem
  `metadata.json`); só o que declara `"KPackageStructure": "Plasma/Applet"` é
  registrado como widget.
- **Idempotente.** Rodar de novo atualiza o que mudou e não duplica registro.
- **O Logseq compila e instala a própria toolchain.** Node 24, Clojure e
  babashka ficam isolados em `~/.local/opt/atena-logseq-toolchain` (nada de root,
  nada de mexer no Node do sistema); o Electron vai para
  `~/.local/opt/atena-logseq`. A primeira execução é longa.
- **O @Search aceita a pasta com outro nome.** `detect_search_dir` procura
  qualquer `search*` que tenha `scripts/install.sh`, porque o fork pode ser
  renomeado no disco.
- **Busca por conteúdo do @Search precisa das ferramentas certas.** O `@Search`
  chama `rg` (arquivos e texto), `pdftotext` (PDFs, tanto na busca por conteúdo
  quanto nos PDFs anexados na barra de pesquisa) e `tesseract` (OCR de imagens)
  em runtime; os pacotes `ripgrep`, `poppler`, `tesseract` e os dados de idioma
  `tesseract-data-eng`/`-por` estão em `PACMAN_PKGS`, e a `verify` falha se
  algum comando não existir.
- **O Docs usa as mesmas ferramentas e um modelo local opcional.** O `@Docs`
  lê o conteúdo com `pdftotext`/`tesseract` e, se houver Ollama em
  `127.0.0.1:11434`, sugere etiquetas com o modelo; o Ollama **não** entra em
  `PACMAN_PKGS` nem na `verify` — sem ele a sugestão cai para o texto e o app
  continua funcionando. O `kdialog` está em `PACMAN_PKGS` só para o *Importar…*
  abrir o seletor do Plasma; sem ele o app usa o diálogo do Java.

### Depois de mudar um projeto

Se a mudança altera o que precisa existir na máquina (pacote, widget, atalho,
autostart, binário em `~/.local`), atualize este script no mesmo commit — o
checklist está em
[`.cursor/rules/bash-installer.mdc`](../.cursor/rules/bash-installer.mdc).

## `android-release.sh`

Builda os APKs Android de release dos dois apps — Notas (`notes/Android`) e
Calendário (`agenda/android`) — **sempre assinados com a mesma chave**, e
verifica a assinatura depois de cada build.

### Por que isso existe

O Android só instala uma atualização por cima quando o APK novo tem o mesmo
`applicationId` **e** a mesma assinatura. Se a keystore for recriada — outra
máquina, `~` formatado, build em CI sem o segredo — o sistema recusa com *"App
not installed"* e a única saída é desinstalar. Desinstalar apaga os dados locais
do app: notas que ainda não subiram, eventos, configurações, token de sync.

Recriar a keystore "só quando dá erro" é o pior dos mundos, porque o erro aparece
no celular, não na máquina de build. Por isso a chave é tratada como
infraestrutura: um cofre versionado à parte do código, com fingerprint conferido
em toda build.

### Onde fica o cofre

Padrão: `~/.config/atena/android-keys` (sobrescreva com `ATENA_ANDROID_KEYS`).

```
~/.config/atena/android-keys/
├── credentials.env        # senhas e alias (chmod 600)
├── notes.jks              # keystore do Notas
├── notes.fingerprint      # SHA-256 esperado do certificado
├── calendar.jks           # keystore do Calendário
└── calendar.fingerprint
```

Nada disso é versionado: `.gitignore` já cobre `*.jks`, `*.keystore` e
`local.properties`. O script escreve os arquivos que o Gradle espera
(`notes/Android/local.properties` e `agenda/android/keystore.properties`)
apontando para o cofre, então um `./gradlew assembleRelease` avulso também
assina certo.

| App | applicationId (release) | Alias | Certificado |
| --- | --- | --- | --- |
| Notas | `com.openappslabs.jotter` | `jotter` | `C731A338…29AF12` |
| Calendário | `org.fossify.calendar` | `atena-calendar` | `2AFB2F9E…E9C319` |

> Cuidado com os builds `debug`: eles usam sufixo no pacote
> (`…jotter.debug`, `org.fossify.calendar.debug`), então **não** atualizam o app
> de release — instalam ao lado. Para subir atualização, use o APK de release.

### Uso

```bash
./scripts/android-release.sh                 # notas + calendário
./scripts/android-release.sh --check         # só valida cofre, SDK e fingerprints
./scripts/android-release.sh --only notes    # um app só
./scripts/android-release.sh --bump          # +1 no versionCode e builda
```

Os APKs são copiados para `~/Downloads/atena-apks` (mude com `ATENA_APK_OUT`),
com `SHA256SUMS.txt` ao lado.

Se o APK sair assinado por uma chave diferente da do cofre, o script **aborta**
em vez de entregar um arquivo que exigiria desinstalação:

```
erro: notas: assinatura DIFERENTE do cofre!
  esperado: c731a338…
  no APK:   9f0b2d11…
```

### Backup — a parte que importa

Perder o cofre é perder a capacidade de atualizar os apps. Faça backup e guarde a
senha em outro lugar:

```bash
./scripts/android-release.sh --backup               # ~/atena-android-keys-<data>.tar.gz.enc
./scripts/android-release.sh --restore <arquivo>    # em outra máquina
```

O backup é um `tar.gz` cifrado com AES-256 (`openssl enc -pbkdf2`), pedindo senha
na hora. Sem a senha ele não abre — e sem o backup não há como recuperar a
assinatura.

### `versionCode` e atualização

Assinatura igual é condição necessária, mas o Android também compara versão:
reinstalar a mesma versão funciona (`adb install -r`), porém rebaixar exige flag.
Quando a mudança for uma release de verdade, rode com `--bump`; o script
incrementa o contador **antes** do build e avisa o valor novo.

O `--bump` altera código-fonte de propósito e de forma explícita:
`notes/Android/app/build.gradle.kts` (`versionCode`) e
`agenda/android/gradle.properties` (`VERSION_CODE`). Commite essa mudança
separada do resto, seguindo a regra de um assunto por commit.
