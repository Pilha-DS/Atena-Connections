# Atena Hub — sincronização por servidor

O **Atena Hub** é um servidor único (Ktor + SQLite) que guarda os snapshots dos
apps e os entrega em qualquer rede. É o método que funciona quando os aparelhos
não estão no mesmo Wi‑Fi: celular no 4G, notebook em outra cidade, servidor
atrás de um domínio.

Ele é **opcional e combinável**. Um app pode usar o Hub ao mesmo tempo que o
[Atena Sync](Atena-Sync.md) e o [Sync Embedded](Sync-Embedded%20.md); a regra de
convergência do Protocolo v1 garante que os três caminhos chegam ao mesmo
resultado.

---

## O que ele guarda

| Coisa | Chave | Observação |
| --- | --- | --- |
| Stream de app | `(app_id, atena_id)` | Um snapshot opaco por stream: o Hub não interpreta o conteúdo |
| Blob | `(app_id, atena_id, nome)` → `sha256` | Arquivos grandes, endereçados por conteúdo |
| Conta | usuário + senha (PBKDF2) | Multiusuário, com token por aparelho |
| Token | hash SHA‑256 | O segredo só aparece uma vez, na criação |

O app define o `contract` (por exemplo `com.openappslabs.jotter/notes@1`) e o
formato do `data`. O Hub só compara `updatedAt`, guarda bytes e aplica
last‑write‑wins com desempate por `originDeviceId`.

---

## Subir o servidor

### Docker (recomendado)

```bash
cd atena-hub
docker compose up -d --build
docker compose logs -f atena-hub
```

Na primeira subida o log mostra o token e a URL. Fixe os valores num `.env`
para não depender do que foi gerado:

```bash
ATENA_TOKEN=SUA_CHAVE
ADMIN_USER=admin
ADMIN_PASSWORD=UMA_SENHA_BOA
ATENA_SIGNUP=controlled
```

| Variável | Padrão | Para que serve |
| --- | --- | --- |
| `ATENA_TOKEN` | gerado | Token master legado; vira o usuário `owner` |
| `ADMIN_USER` | vazio | Login da tela `/admin` (sem os dois, a tela responde 404) |
| `ADMIN_PASSWORD` | vazio | Senha da tela `/admin` |
| `ATENA_SIGNUP` | `controlled` | `public` abre `/api/v1/auth/register` |
| `ATENA_PASSWORD_MIN` | `10` | Tamanho mínimo da senha das contas |
| `ATENA_HOST_PORT` | `8080` | Porta publicada no host |
| `ATENA_MAX_SNAPSHOT_KB` | `8192` | Teto de um snapshot de app |
| `ATENA_MAX_BLOB_MB` | `256` | Teto de um arquivo |

### Sem Docker (binário)

```bash
cd atena-hub
./gradlew installDist
ATENA_PORT=18087 ATENA_DATA_DIR="$HOME/.local/share/atena-hub" \
ATENA_TOKEN=SUA_CHAVE ADMIN_USER=admin ADMIN_PASSWORD=UMA_SENHA_BOA \
build/install/atena-hub/bin/atena-hub
```

Use uma porta fora das comuns (8080, 3000, 5000) quando houver outro serviço na
máquina. O cliente recebe a URL completa, então a porta escolhida é a que vale.

### Conferir

```bash
curl -fsS http://127.0.0.1:18087/health
curl -fsS http://127.0.0.1:18087/api/v1/auth/mode
```

`/health` responde `{"status":"ok","version":"3.0.0",...}`. A tela principal
fica em `/` e a administração em `/admin`.

---

## Contas e tokens

Há dois jeitos de o app se autenticar:

1. **Token master** (`ATENA_TOKEN`): simples, um único segredo para todos os
   aparelhos. Bom para uso pessoal e para migrar sem tocar nos apps.
2. **Conta + token por aparelho**: o app faz login em `/api/v1/auth/login`
   (ou registro, se o cadastro for público) e recebe um token próprio. É o
   caminho recomendado para várias pessoas no mesmo servidor, porque revogar um
   aparelho não derruba os outros.

O token de conta aparece **uma única vez**. O servidor guarda só o hash; se
perder, revogue na tela `/admin` e crie outro.

### Cadastro controlado ou público

- `controlled` (padrão): só o administrador cria contas em `/admin`.
- `public`: qualquer pessoa que alcance o servidor pode criar conta. Só use com
  TLS e, de preferência, atrás de um proxy com limite de taxa.

---

## Nos apps

Cada app tem um seletor de métodos (três interruptores independentes:
**Embedded**, **Atena Sync** e **Hub**). Para o Hub, os campos são:

| Campo | Exemplo | Observação |
| --- | --- | --- |
| Servidor | `https://notas.exemplo.com` | Com TLS o app usa `https://`; IP privado usa `http://` |
| Usuário | `ana` | Necessário para conta; vazio usa o token master |
| Senha | `…` | Só no login; não é guardada |
| Token | `…` | Recebido no login, guardado por aparelho |

O app valida o servidor antes de salvar (`/api/v1/auth/mode` ou `/api/v1/ping`)
e sincroniza na hora. Depois, cada rodada de sync é uma listagem
(`GET /api/v1/apps`) seguida de pull/push apenas do que mudou. O acesso ao Hub
passa pela fachada `AtenaSync` (modo `HUB` direto ou via `SERVICE`) e herda a
política de rede Wi‑Fi/LAN por padrão: em celular ou rede medida a chamada é
bloqueada antes de sair do aparelho, a menos que o usuário/desenvolvedor habilite
`allowMobileData`/`allowMetered` explicitamente. No `AUTO`, o `SERVICE` tem
preferência e o Hub direto só roda quando o serviço não está disponível; os apps
não guardam URL nem token do hub quando usam o daemon.

### O que cada app envia

| App | `app_id` | `contract` | Conteúdo do snapshot |
| --- | --- | --- | --- |
| Jotter | `com.openappslabs.jotter` | `com.openappslabs.jotter/notes@1` | Notas, categorias e tombstones |
| Agenda | `com.openappslabs.agenda` | `com.openappslabs.agenda/events@1` | Eventos |
| Agenda | `com.openappslabs.agenda` | `com.openappslabs.agenda/timers@1` | Temporizadores |

---

## Como o conflito é resolvido

1. O app grava no banco local e cria um `updatedAt` **novo** (relógio de
   escrita do app).
2. O snapshot sobe com `updatedAt` e `originDeviceId`.
3. Se o Hub já tem uma versão com relógio maior, ele responde `409` com o
   vencedor; o app mescla sob o próprio `contract` (não perde dado).
4. Se o relógio local vence, o Hub grava e incrementa a `revision`.
5. Um pull **copia** o relógio do vencedor e não cria outro. É isso que impede
   o vaivém quando dois métodos estão ligados ao mesmo tempo.

Empate de relógio é decidido pelo `originDeviceId` (maior vence), então os
replicas chegam ao mesmo vencedor sem combinar nada.

---

## Melhores práticas

- **TLS na frente do Hub.** Token viaja no cabeçalho `Authorization`; sem TLS
  ele passa em claro. Use um proxy reverso (Caddy, nginx, Traefik) e mantenha o
  container só na rede interna.
- **Um token por aparelho.** Assim revogar um celular perdido não afeta o
  notebook.
- **Backup do volume.** O banco e os blobs vivem no volume `jotter-data`
  (`/data`). Faça backup do volume, não só do `.json`.
- **Cadastro controlado por padrão.** Abra `public` só quando realmente quiser
  que estranhos criem conta.
- **Porta incomum no host** (`ATENA_HOST_PORT=8090`, por exemplo) evita
  conflito com outros serviços.
- **Não use o Hub como único caminho.** Deixe o Embedded ou o Sync ligado para
  continuar funcionando quando o servidor cair (em `AUTO`, o sync local prefere
  o serviço e usa o Hub direto como fallback).
- **Só habilite dados móveis para o Hub quando fizer sentido.** O padrão do SDK
  bloqueia celular/rede medida; em `AUTO` com Sync local, o serviço continua
  alcançável por loopback mesmo com a rota padrão em dados móveis.
- **Acompanhe `/admin`.** Últimas sincronizações, tamanho por stream e tokens
  revogados aparecem lá.

---

## Benefícios

- Funciona **entre redes diferentes** (4G, outra cidade, outro provedor).
- **Multiusuário** de verdade: contas, tokens por aparelho, isolamento.
- **Disponibilidade**: o servidor é o ponto estável; os apps podem ficar
  offline e sincronizar depois.
- **Zero configuração de rede local**: não depende de mDNS/NSD nem de os
  aparelhos se verem.
- **Histórico central** para auditoria: quem enviou o quê e quando.
- Um único lugar para backup e para política de acesso.

## Malefícios

- **Custo de infraestrutura**: máquina, domínio, TLS, backup.
- **O servidor vê o `data` em claro** (o Hub não faz E2EE). Notas criptografadas
  pelo app continuam ciphertext, mas o formato é responsabilidade do app.
- **Depende de internet**; sem servidor no ar, esse método não sincroniza
  (os outros dois continuam).
- **Latência e franquia**: cada rodada consome rede móvel; snapshots grandes
  custam caro no 4G.
- **Superfície de ataque**: endpoint público exige TLS, senha forte e limite de
  tentativas (o Hub já limita login/cadastro por IP).
- **Um ponto de falha**: se o servidor morrer e não houver outro método ligado,
  os aparelhos ficam isolados.

---

## Diagnóstico

| Sintoma | Causa provável | O que fazer |
| --- | --- | --- |
| `401 unauthorized` | token errado/revogado | crie outro token em `/admin` e recole no app |
| `403 signup is controlled` | cadastro fechado | peça conta ao admin ou use token master |
| `409` repetido | outro aparelho com relógio maior | normal; o app mescla e converge |
| `413 snapshot too large` | payload acima do teto | aumente `ATENA_MAX_SNAPSHOT_KB` ou divida o stream |
| `404` em `/admin` | login não configurado | defina `ADMIN_USER` e `ADMIN_PASSWORD` |
| app não conecta no celular | `localhost` no celular é o próprio celular | use o IP da máquina ou o domínio |
| TLS inválido | certificado self‑signed | use um certificado válido ou confie no CA no aparelho |

---

## Ver também

- [PROTOCOL.md](../PROTOCOL.md) — identidade, envelope, erros e a regra antiloop.
- [Atena Sync](Atena-Sync.md) — o serviço compartilhado na LAN.
- [Sync Embedded](Sync-Embedded%20.md) — o motor dentro do app, sem serviço.
