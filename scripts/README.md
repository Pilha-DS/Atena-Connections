# scripts

Ferramentas que cruzam os projetos do monorepo. Não criam dependência de build
entre eles: só orquestram comandos que cada projeto já sabe rodar.

| Script | Para quê |
| --- | --- |
| `install-kde-arch.sh` | instala tudo no Arch + KDE Plasma 6 (sync, apps, widgets, deps, hub) |
| `cpu-guard.sh` | reserva dura de RAM para o essencial e 10% de CPU; o resto divide um pool |
| `atena-host-guard.sh` | teto de memória dos containers Docker e swap zram maior (root) |
| `android-emulator.sh` | emulador Android (AVD API 36) para testar os apps: sobe, instala APKs, liga o perfil "pior caso" (ColorOS) e desliga |
| `android-release.sh` | builda APKs de release assinados com o cofre persistente |

## `install-kde-arch.sh`

Porta de entrada do monorepo numa máquina Arch Linux com KDE Plasma 6.

```bash
./scripts/install-kde-arch.sh              # sync + notas + agenda + docs + @Search
./scripts/install-kde-arch.sh --hub        # + Atena Hub (docker compose)
./scripts/install-kde-arch.sh --check      # confere ambiente e estado, não altera nada
./scripts/install-kde-arch.sh --only sync,notes
./scripts/install-kde-arch.sh --uninstall  # remove (preserva dados)
```

| Etapa | O que faz |
| --- | --- |
| ambiente | exige Arch (ou `--force`) e detecta Plasma 6 |
| dependências | `pacman -S --needed` só do que falta (`PACMAN_PKGS`) |
| configuração | cria `~/.local/state/atena` e põe `~/.local/bin` no PATH da sessão gráfica via drop-in do `plasma-plasmashell.service` (o `environment.d` não aplica `PATH`; reinicie o plasmashell para valer na hora) |
| guarda | chama `scripts/cpu-guard.sh`: reserva dura para o essencial + pool compartilhado |
| sync | chama `atena-sync/install.sh` (daemon LAN em `127.0.0.1:18765`) |
| apps | chama o `install.sh` de `jotter/linux-arch-kde`, `agenda/linux-arch-kde`, `docs/` e o `build-and-install.sh` do `@Search` (compila o fork) |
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

## `cpu-guard.sh`

Reserva **10% da máquina** para o sistema — e para os apps que você escolher —
mesmo quando um build, um navegador ou o Baloo tentam ocupar tudo. Usa cgroups
v2 do systemd e **não precisa de root**.

```bash
./scripts/cpu-guard.sh              # aplica/atualiza
./scripts/cpu-guard.sh --check      # confere; sai 1 se divergir
./scripts/cpu-guard.sh --uninstall  # remove (apps e dados intactos)
```

Grupo protegido (**core + KDE + @Search**): 10% de CPU e uma reserva **dura** de
RAM que os apps não conseguem tomar. O resto divide um pool.

| Slice | CPU | RAM | Para quê |
| --- | --- | --- | --- |
| `app.slice` | 85% | pool inteiro como `MemoryMax` | apps comuns (editor, navegador, builds) |
| `background.slice` | 5% | 4% do pool | indexador (Baloo) e tarefas de fundo |
| `session.slice` | sem teto | **`MemoryMin` 19% (~6 GB) + `MemoryLow`** | KWin, plasmashell **e @Search** |
| `priority.slice` | sem teto | — | apps lançados com `atena-priority` |

### Reserva dura + pool, sem somar tetos

O modelo anterior somava tetos, e isso desperdiçava RAM: ollama e Docker ficam
ociosos a maior parte do tempo, mas a parte deles ficava parada enquanto os apps
passavam aperto. Pior: se a soma dos tetos passasse da RAM física, o kernel
escolhia quem morre **antes** de qualquer `MemoryMax` agir.

Agora só o essencial é garantido, e o resto é pool:

```
RAM total                                 31772 MiB
  essencial    MemoryMin (intocável)       6036 MiB   19%
  daemons      system.slice (folga)        1906 MiB
  pool compartilhado                      25736 MiB   81%
```

Dentro do pool **os `MemoryMax` não somam** — cada um pode usar o pool inteiro
quando os outros estão ociosos. A ordem de quem cede vem do `MemoryLow`:

| Consumidor | `MemoryLow` (prioridade) | `MemoryHigh` (freio) | `MemoryMax` |
| --- | --- | --- | --- |
| ollama | 953 MiB | 8260 MiB | pool |
| atena-docker | 1906 MiB | 8260 MiB | pool |
| app.slice | 0 | 95% do pool | pool |
| background.slice | 0 | 4% do pool | 4% do pool |

`MemoryLow` é o que dá prioridade ao ollama: quando um modelo carrega, o kernel
reclama primeiro de quem está **acima** do próprio low — ou seja, dos apps, que
têm low=0. E é inerte quando o serviço está ocioso, então nesse caso os apps
usam o pool inteiro.

> `MemoryLow` só ordena **irmãos**. Por isso docker e ollama passam a viver em
> `atena.slice` (o ollama via `Slice=atena.slice` no drop-in): assim o low
> agregado deles vale no nível da raiz, contra `user.slice`, onde ficam os apps.

`MemoryMin` é diferente: é garantia **absoluta**, o kernel nunca reclama essas
páginas, em qualquer nível da árvore. É o que impede um app de derrubar o
desktop.

> O launcher `vicinae` (@Search) sai de `app.slice` e entra em `session.slice`
> por drop-in em `~/.config/systemd/user/vicinae.service.d/10-atena-reserve.conf`.
> Como a unit usa `--replace` com `KillMode=process`, o processo antigo segura o
> cgroup; depois de instalar o drop-in, pare a unit, mate o que sobrar no cgroup
> antigo e suba de novo (ou apenas faça logout/login).

`MemoryHigh` é o freio: acima dele o kernel reclama cache e desacelera a slice.
`MemoryMax` é o último recurso: o kernel mata um processo **dentro da slice**,
nunca a máquina inteira.

Como `app` + `background` somam 90%, os 10% restantes **não podem** ser tomados
pelos apps comuns. Quem usa a reserva é o desktop e o que você promover:

```bash
atena-priority firefox          # ou troque o Exec= do .desktop
```

Os percentuais vêm de `~/.config/atena/cpu-guard.conf` (ou de variável de
ambiente, que vence o arquivo): `ATENA_CPU_APP_PCT`, `ATENA_CPU_BG_PCT`,
`ATENA_MEM_SESSION_MIN_PCT`, `ATENA_MEM_SYSTEM_PCT`, `ATENA_MEM_APP_HIGH_PCT`,
`ATENA_MEM_BG_PCT`, `ATENA_MEM_BG_MAX_PCT`, `ATENA_MEM_OLLAMA_LOW_PCT`,
`ATENA_MEM_OLLAMA_HIGH_PCT`, `ATENA_MEM_DOCKER_LOW_PCT`,
`ATENA_MEM_DOCKER_HIGH_PCT`.

Os tetos nominais de `app` + `background` + Docker + ollama não precisam caber
na RAM: a garantia real é o `MemoryMin` do essencial. Sob pressão, o kernel tira
memória de quem está acima do `MemoryLow` — os apps — antes de encostar no
essencial.

Fica tudo em `~/.config/systemd/user/` e `~/.local/bin/atena-priority`. A única
pendência de root é o `systemd-oomd` (opcional): ele escolhe o app pela pressão
de memória antes do `MemoryMax`; sem ele, quem mata no limite é o kernel.

> **Não alcança containers.** Docker roda em `system.slice`, fora destas slices.
> Para isso existe o [`atena-host-guard.sh`](#atena-host-guardsh).

```bash
sudo systemctl enable --now systemd-oomd.service systemd-oomd.socket
```

O `install-kde-arch.sh` chama este script por padrão; use `--no-guard` para pular.

## `atena-host-guard.sh`

Fecha os furos que o `cpu-guard.sh` não alcança: **containers Docker rodam em
`system.slice`**, não em `app.slice`. Em 25/11 um worker chegou a 17,9 GB,
encheu a swap de 4 GB e disparou um OOM global (`task_memcg=/system.slice/docker-…`)
que derrubou a sessão.

```bash
sudo ./scripts/atena-host-guard.sh              # aplica (reinicia o docker)
sudo ./scripts/atena-host-guard.sh --check      # confere; sai 1 se divergir
sudo ./scripts/atena-host-guard.sh --no-restart # aplica sem reiniciar serviços
sudo ./scripts/atena-host-guard.sh --uninstall  # desfaz
```

| O que faz | Como |
| --- | --- |
| slice pai dos serviços | cria `atena.slice` com `MemoryLow` agregado (9% da RAM) para docker e ollama valerem contra os apps no nível da raiz |
| memória dos containers | cria `atena-docker.slice` (`MemoryLow` 6%, `MemoryHigh` 26%, `MemoryMax` = pool) e põe `cgroup-parent` no `/etc/docker/daemon.json`, preservando as outras chaves |
| memória do ollama | drop-in em `/etc/systemd/system/ollama.service.d/90-atena-mem.conf` com `Slice=atena.slice`, `MemoryLow` 3%, `MemoryHigh` 26% e `MemoryMax` = pool |
| swap maior | drop-in do zram-generator em `/etc/systemd/zram-generator.conf.d/atena.conf` com `zram-size = min(ram / 2, 12288)` |

Os valores saem de `ATENA_MEM_DOCKER_LOW_PCT`, `ATENA_MEM_DOCKER_HIGH_PCT`,
`ATENA_MEM_OLLAMA_LOW_PCT` e `ATENA_MEM_OLLAMA_HIGH_PCT` em
`~/.config/atena/cpu-guard.conf` (do usuário que chamou o `sudo`), e o pool é
calculado a partir de `ATENA_MEM_SESSION_MIN_PCT`. Sobrescreva pontualmente com
`ATENA_DOCKER_MEM_LOW`, `ATENA_DOCKER_MEM_HIGH`, `ATENA_DOCKER_MEM_MAX`,
`ATENA_OLLAMA_MEM_LOW`, `ATENA_OLLAMA_MEM_HIGH`, `ATENA_OLLAMA_MEM_MAX` e
`ATENA_ZRAM_SIZE`.
O `daemon.json` original fica em `/var/lib/atena-host-guard/daemon.json`.

O `MemoryHigh` de 26% (~8 GB) é o que evita o incidente de 17,9 GB: um worker
que estoure esse ponto é freado em swap em vez de chegar ao pool inteiro. O
`MemoryMax` = pool só age se ele passar do freio e consumir tudo.

Reiniciar o docker **para e sobe os containers de novo**; volumes e dados não
são tocados, mas o serviço fica indisponível por alguns segundos.

## `android-emulator.sh`

Emulador Android para testar os apps do monorepo. Usa o SDK de
`$ANDROID_HOME` (ou `~/Android/Sdk`), a imagem `android-36;google_apis;x86_64`
(serve aos apps com `targetSdk` 35/36) e o perfil `pixel_6`. Precisa de KVM
(`/dev/kvm`) e de `cmdline-tools`.

Requisitos para usar do zero (máquina nova):

| Requisito | Como conferir | Se faltar |
| --- | --- | --- |
| Android SDK em `~/Android/Sdk` ou `$ANDROID_HOME` | `ls "$ANDROID_HOME"` | instale o command-line tools do Android (o script exige `cmdline-tools/latest/bin/sdkmanager`) |
| `platform-tools` (adb) | `command -v adb` | `sdkmanager "platform-tools"` |
| `cmdline-tools` | `ls "$ANDROID_HOME/cmdline-tools/latest/bin"` | pacote do SDK; sem ele o script aborta com mensagem clara |
| KVM acessível pelo usuário | `test -r /dev/kvm && test -w /dev/kvm` | grupo `kvm` (ou permissão do dispositivo) |

Passo a passo para subir do zero e testar um app no pior cenário:

```bash
./scripts/android-emulator.sh setup               # baixa emulador + imagem e cria o AVD (uma vez)
./scripts/android-emulator.sh start               # sobe o emulador e espera o boot
./scripts/android-emulator.sh coloros on          # deixa no pior caso (tipo ColorOS)
./scripts/android-emulator.sh install ~/Downloads/atena-apks/atena-notes-release.apk
./scripts/android-emulator.sh coloros status      # confere o que ficou valendo
./scripts/android-emulator.sh stop                # desliga (dados de teste preservados no AVD)
```

Comandos:

```bash
./scripts/android-emulator.sh setup        # instala emulador + imagem e cria o AVD
./scripts/android-emulator.sh start        # sobe o emulador e espera boot_completed
./scripts/android-emulator.sh status       # mostra AVD e `adb devices`
./scripts/android-emulator.sh install ~/Downloads/atena-apks/atena-notes-release.apk
./scripts/android-emulator.sh coloros on   # liga o perfil pior caso (tipo ColorOS)
./scripts/android-emulator.sh coloros status
./scripts/android-emulator.sh coloros off
./scripts/android-emulator.sh stop         # desliga o emulador
./scripts/android-emulator.sh uninstall    # remove AVD, emulador e imagem
```

| Variável | Padrão | Para quê |
| --- | --- | --- |
| `ANDROID_HOME` | `~/Android/Sdk` | pasta do Android SDK |
| `ATENA_AVD` | `Atena_API_36` | nome do AVD criado/usado |
| `ATENA_EMULATOR_HEADLESS` | `0` | `1` sobe sem janela |
| `ATENA_APK_OUT` | `~/Downloads/atena-apks` | pasta de APKs citada na mensagem do `install` |
| `ATENA_AVD_DEVICE` | `pixel_6` | perfil de aparelho do `avdmanager` |
| `ATENA_SYSTEM_IMAGE` | `system-images;android-36;google_apis;x86_64` | imagem do AVD |
| `ATENA_COLOROS_WATCHDOG` | `1` | `0` liga o perfil ColorOS sem o watchdog de tela |

O AVD é ajustado para 4 GB de RAM, 6 GB de dados, GPU habilitada e teclado do
host. O log do último boot fica em `~/.local/state/atena/emulator.log`.
`uninstall` apaga os dados de teste do AVD; não mexe nos APKs nem no SDK fora
dos pacotes do emulador. Para recriar o AVD sem mexer nos pacotes do SDK:
apague `~/.android/avd/Atena_API_36.avd` e rode `setup` de novo.

Onde olhar quando algo falha:

| Sintoma | Onde ver |
| --- | --- |
| emulador não sobe / fecha sozinho | `~/.local/state/atena/emulator.log` |
| boot demora (sem aceleração) | confira KVM (`emulator-check accel`) |
| `install` diz "nenhum emulador rodando" | `./scripts/android-emulator.sh start` antes |
| perfil não parece ativo | `./scripts/android-emulator.sh coloros status` |
| watchdog não matou o app com a tela apagada | `~/.local/state/atena/coloros-watchdog.log` |
| APKs para instalar | `~/Downloads/atena-apks/` (gerados por `android-release.sh`) |

### Perfil `coloros` (pior caso)

O perfil aproxima o emulador do comportamento mais agressivo de ROMs
Oppo/OnePlus (ColorOS/OxygenOS), para os apps serem sempre testados no pior
cenário. Ele vale para os pacotes do monorepo instalados
(`com.openappslabs.*`, `dev.openappslabs.*` e `org.fossify.calendar*`):

| Ajuste | O que simula |
| --- | --- |
| `always_finish_activities=1` | "Não manter atividades": a activity morre ao sair |
| `RUN_ANY_IN_BACKGROUND`/`RUN_IN_BACKGROUND` ignorados | bloqueia subir o app/serviço em segundo plano (inclusive no boot) |
| stand-by `restricted` + restrição `background_restricted` | jobs, alarmes e rede em segundo plano limitados |
| remoção do allowlist de bateria | Doze/restrições sem exceção |
| `max_phantom_processes=1`, `max_cached_processes=1`, freezer ligado | mata/congela processos em cache e árvores de processo extras |
| `device_idle_constants` curtos | Doze entra segundos depois da tela apagar |
| watchdog do host | com a tela apagada, `am force-stop` nos apps Atena em execução |

O perfil fica gravado em `~/.local/state/atena/coloros-worst-case.enabled` e é
reaplicado automaticamente no `start` e depois de cada `install`. `coloros off`
desfaz tudo e para o watchdog; `coloros status` mostra os valores efetivos.
O watchdog roda no host (log em `~/.local/state/atena/coloros-watchdog.log`) e
sai sozinho quando o emulador desliga ou o perfil é desligado.

Nota: o AOSP não tem as telas proprietárias do ColorOS (auto-start do OEM,
freezer próprio). O emulador reproduz o efeito por restrições do Android; em
alguns pacotes o sistema limita o stand-by a `working_set` (20), mas as demais
restrições e o watchdog continuam valendo.

## `android-release.sh`

Builda os APKs Android de release dos dois apps — Notas (`jotter/Android`) e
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
(`jotter/Android/local.properties` e `agenda/android/keystore.properties`)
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
`jotter/Android/app/build.gradle.kts` (`versionCode`) e
`agenda/android/gradle.properties` (`VERSION_CODE`). Commite essa mudança
separada do resto, seguindo a regra de um assunto por commit.
