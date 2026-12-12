# atena-mcp

Ponte **MCP** entre o [Jarvis](../PersonalJarvis) e o [Atena Hub](../atena-hub):
transforma as notas do Jotter e os eventos da Agenda em ferramentas que o agente
chama sozinho, por voz ou no chat.

```
Jarvis ── (stdio, JSON-RPC) ──> atena-mcp ── (HTTP + token) ──> Atena Hub
```

Não abre banco, não lê arquivo interno de outro projeto e não roda como
serviço: é um processo filho do Jarvis, conversando com o hub pelo mesmo
contrato REST que o celular e o desktop usam.

## O que ele sabe fazer

| Ferramenta | Para quê |
| --- | --- |
| `hub_status` | hub no ar? token aceito? quantas notas, quais aparelhos sincronizaram |
| `notes_search` | buscar nota por texto e/ou categoria |
| `note_get` | ler uma nota inteira pelo `uuid` |
| `note_create` | **criar** nota (título, corpo, categoria, fixada) |
| `agenda_list` | listar eventos numa janela de tempo |
| `agenda_create` | **criar** evento (início, fim, dia inteiro, local) |
| `agenda_update` | **alterar** um evento pelo `uuid` |
| `pc_status` | o PC está ligado? há quanto tempo, memória, disco, IP, se aceita comandos |
| `pc_notify` | mostrar uma notificação no desktop do PC |

Por baixo, as rotas do hub:

| Rota | Uso aqui |
| --- | --- |
| `GET /api/v1/tools/jotter/notes[/{uuid}]` | leitura (busca, `limit` 1–500) |
| `POST /api/v1/sync` | escrita de nota; é o stream do Jotter, com LWW |
| `POST /api/v1/tools/agenda/sync` | leitura e escrita de eventos |
| `POST /api/v1/relay/{deviceId}` | entregar um comando assinado ao PC |
| `GET /api/v1/relay/{deviceId}?since=` | buscar a resposta do PC |
| `DELETE /api/v1/relay/{deviceId}?through=` | confirmar o que já foi lido |

Autenticação: `Authorization: Bearer <token>`, sempre. O token aparece no log do
container do hub na primeira subida.

## Requisitos

- Python 3.11 ou mais novo.
- Um Atena Hub acessível e o token dele.
- Jarvis 6.x, que carrega servidores MCP de `mcp.json`.

Rede só na instalação (o `pip` busca o SDK do MCP). O uso em si não depende de
internet, só do hub.

## Alternativa local (sem hub)

O fork do [Vicinae](../vicinae) lê e grava as mesmas bases dos apps e expõe
notas, agenda e arquivos por `vicinae mcp`. Não depende do hub:

```
Jarvis ── (stdio, JSON-RPC) ──> vicinae mcp ──> ~/.local/share/jotter/jotter_db
                                             └─> ~/.local/share/agenda/agenda.db
```

| | `atena-mcp` | `vicinae mcp` |
| --- | --- | --- |
| Hub no ar | obrigatório | não precisa |
| Notas | `notes_search`, `note_get`, `note_create` | `notes_search`, `notes_read`, `notes_create`, `notes_update`, `notes_delete` |
| Agenda | `agenda_list`, `agenda_create`, `agenda_update` | `agenda_search`, `agenda_read`, `agenda_create`, `agenda_update`, `agenda_delete` |
| Ligar/notificar o PC | `pc_status`, `pc_notify` | não tem |
| Busca de arquivos | não tem | `files_search`, `system_open` |

Os dois podem conviver no `mcp.json`: o Jarvis prefixa cada ferramenta com o
servidor (`vicinae/notes_search`, `atena-hub/notes_search`). Se o hub estiver
fora do ar, deixe `enabled: false` no `atena-hub` — as chamadas falhariam.

## Instalar

```bash
cd atena-mcp
./install.sh
```

O instalador cria um venv próprio em `~/.local/share/atena-mcp/venv` (fora do
venv do Jarvis, para uma atualização do app não levar a ponte junto), instala o
pacote e deixa o atalho `~/.local/bin/atena-mcp`. Escreve só em `$HOME`, não usa
root e pode rodar de novo para atualizar.

Ele também cria `~/.config/atena-mcp/config.toml` com permissão `600` se o
arquivo ainda não existe, e imprime o bloco de `mcp.json` já com o caminho
absoluto — copie de lá.

```bash
./install.sh --check        # confere arquivos e testa a conexão com o hub
./install.sh --uninstall    # remove atalho e venv; preserva o config
./install.sh --uninstall --purge   # remove também o config (o token vai junto)
```

## Configurar

| Variável | Padrão | Para quê |
| --- | --- | --- |
| `ATENA_HUB_URL` | do arquivo | endereço base do hub, sem `/api/v1` (ex.: `http://192.168.1.10:8080`) |
| `ATENA_HUB_TOKEN` | do arquivo | token do hub |
| `ATENA_MCP_DEVICE_ID` | `jarvis` | id estável que o hub usa só para registrar o dispositivo |
| `ATENA_MCP_DEVICE_NAME` | `Jarvis` | nome que aparece na lista de dispositivos do hub |
| `ATENA_MCP_PC_DEVICE` | do arquivo | id de relay do PC (o mesmo do `atena-sync`); sem ele as `pc_*` ficam desligadas |
| `ATENA_MCP_PC_REPLY_TO` | `jarvis-mcp` | inbox própria onde a resposta do PC é lida |
| `ATENA_MCP_PC_TIMEOUT` | `25` | segundos de espera pela resposta antes de dizer "não respondeu" |
| `ATENA_MCP_PC_KEY` | `commands.key` | chave privada Ed25519 dos comandos |

Ambiente vence o arquivo. O arquivo é `$XDG_CONFIG_HOME/atena-mcp/config.toml`
(`~/.config/...` por padrão):

```toml
[hub]
url = "http://192.168.1.10:8080"
token = "SEU_TOKEN"
```

Escolha um dos dois: token no arquivo (600, e fora de backup compartilhado) ou
só em variável de ambiente. Nunca no `mcp.json`.

No Jarvis, o servidor entra em `mcp.json`, na seção `mcpServers` — veja
[`mcp.json.example`](mcp.json.example):

```json
"atena-hub": {
  "command": "/home/SEU_USUARIO/.local/bin/atena-mcp",
  "args": [],
  "enabled": true,
  "description": "Notas e agenda do Atena Hub"
}
```

Depois de salvar, reinicie o Jarvis (ou reconecte o servidor MCP na tela de
plugins): as ferramentas aparecem no brain sem reiniciar nada mais.

## Comandar o PC

O Jarvis pode rodar só no servidor e ainda assim mexer no PC: o hub é o ponto de
encontro, e o `atena-sync` do desktop é o executor. Não há VPN nem porta aberta —
este processo deixa um frame na fila `<deviceId>.relay` do hub e o daemon, que
já faz poll a cada 5 s, executa e responde.

O transporte é o hub, mas **quem autoriza é a assinatura**: cada comando sai
assinado com Ed25519 e o PC só executa o que verificar com a pública que ele
tem. Um token do hub vazado enche a fila — não roda nada.

```bash
# 1. no servidor (uma vez): cria commands.key + commands.pub
atena-mcp --gen-keys

# 2. no PC: a chave pública, no lugar que o atena-sync lê
install -Dm644 commands.pub ~/.config/atena-sync/commands.pub
```

```toml
[pc]
# id do atena-sync do PC (o `hub_status` lista os dispositivos)
device_id = "xx_home"
# inbox desta ponte; deixe o padrão para não disputar com outros leitores
reply_to = "jarvis-mcp"
timeout_seconds = 25
```

O comando vai com `ts` (epoch ms) e um `id` de uuid; o daemon recusa o que
estiver mais de 4 minutos fora do relógio dele e descarta `id` repetido — as
duas coisas fecham a janela de replay de um frame que ficou na fila. Detalhes do
frame em [`../atena-sync/CONTRACT.md`](../atena-sync/CONTRACT.md).

**Latência.** O daemon não é avisado: ele busca a fila no ciclo dele, a cada
**1 s** no Wi-Fi (`ATENA_SYNC_INBOX_POLL_MS` no PC) e 30 s no celular. Então uma
resposta leva ~1 s em casa; fora do Wi-Fi o canal nem faz poll, e o
`timeout_seconds` (padrão 25 s) existe para o caso de o PC estar dormindo.

Sem `commands.pub` no PC o canal fica inerte (o log diz `relay commands idle`) e
o `pc_status` acaba em "o PC não respondeu em 25 s" — o resto do sync não muda.

```bash
atena-mcp --check   # mostra o hub, a chave e se o PC respondeu agora
```

## Usar

Frases que caem direto nas ferramentas:

- "anota que o cliente pediu prazo de sexta" → `note_create`
- "o que eu anotei sobre a reunião de ontem?" → `notes_search`
- "marca dentista quinta às 15h" → `agenda_create`
- "o que eu tenho essa semana?" → `agenda_list`
- "muda a reunião pra 16h" → `agenda_update`

Verificação manual, sem passar pelo Jarvis:

```bash
atena-mcp --check
```

## O que não faz

- **Não edita nem apaga nota.** O corpo de uma nota é do aparelho que a criou;
  sobrescrever de fora é o tipo de escrita que ninguém consegue desfazer. Criar,
  buscar e ler — edição fica no Jotter.
- **Não apaga evento.** `agenda_update` altera; apagar é no app da Agenda, onde
  tem desfazer.
- **Não lê nota criptografada.** O hub guarda só o ciphertext e a senha nunca
  sai do Jotter; a ferramenta devolve um aviso em vez de fingir que leu.
- **Não resolve conflito a favor do Jarvis.** O desempate é por `updatedTime`
  (LWW): relógio adiantado ganha. As ferramentas avisam quando a máquina está
  mais de 2 minutos fora do horário do hub.
- **Não executa comando arbitrário no PC.** A lista de ações é fechada
  (`status`, `notify`) e vive no `atena-sync`; não existe shell, script nem
  caminho de arquivo. Cada ação nova é uma decisão explícita nos dois lados.

## No servidor

O Jarvis que roda no Kubernetes usa a mesma ponte, dentro da imagem dele. O
passo a passo (imagem derivada, Secret e `mcp.json` no volume) está em
[`deploy/README.md`](deploy/README.md).

## Estrutura

```
atena-mcp/
├── src/atena_mcp/
│   ├── config.py    fonte da URL/token e do PC (ambiente, depois arquivo)
│   ├── hub.py       cliente HTTP do hub (rotas, erro legível, sem retry)
│   ├── pc.py        comandos assinados ao PC, pela fila de relay do hub
│   ├── sign.py      par Ed25519: assina aqui, o PC só verifica
│   ├── times.py     epoch ms ↔ ISO 8601, dia inteiro, fuso local
│   └── server.py    servidor MCP: as nove ferramentas + --check/--gen-keys
├── tests/           testes offline, com um hub falso em thread
├── deploy/          imagem derivada e mcp.json do pod
├── install.sh       instala/atualiza/remove no $HOME
└── mcp.json.example
```

## Testes

Não tocam na rede: sobem um hub falso e conferem o contrato (nomes em camelCase,
cursor no create, dia inteiro no fuso local, merge do update). O canal do PC tem
testes próprios — assinatura conferida com a pública, correlação por `id`, ack
da fila e timeout — com um relay falso em memória e um "PC" que é um callback.

```bash
cd atena-mcp
PYTHONPATH=src ~/.local/share/atena-mcp/venv/bin/python -m unittest discover -s tests -v
```

`PYTHONPATH=src` faz o teste rodar no código da pasta, não na cópia instalada
(o `install.sh` copia; editar e não reinstalar deixaria o app numa versão
antiga).

## Problemas comuns

| Sintoma | Causa |
| --- | --- |
| `falta o token do hub` | `[hub].token` ainda é o placeholder, ou `ATENA_HUB_TOKEN` vazio |
| `o Atena Hub recusou o token` | token de outro hub, ou revogado no `/admin`; o token bom está no log do container |
| `o Atena Hub não respondeu` | URL errada, hub desligado, ou a máquina não alcança o endereço (VPN/rede) |
| `o Atena Hub respondeu algo que não é JSON` | a URL aponta para outro serviço na mesma porta (a 8080 é disputada) |
| Ferramenta não aparece no Jarvis | entrada fora de `mcpServers` no `mcp.json`, caminho do `command` errado, ou MCP desativado |
| Nota criada mas não aparece no celular | o aparelho ainda não sincronizou; confira o cursor no `hub_status` |
| Conflito estranho de horário | relógio da máquina fora do horário do hub — o aviso aparece na resposta |
| `No module named 'mcp.server.fastmcp'` | alguém instalou o SDK 2.x por fora (pip global); o `./install.sh` fixa `mcp<2`, que é o API que o Jarvis 6.x usa |
| `ModuleNotFoundError` em `pydantic_core` ao chamar o atalho | `PYTHONPATH` do Jarvis chegou ao processo filho; o launcher gerado pelo `install.sh` limpa isso — rode o install de novo se o arquivo foi substituído |
| `nenhum PC configurado` | falta `[pc].device_id` no `config.toml` |
| `o PC (…) não respondeu em 25 s` | PC desligado, `atena-sync` parado, ou sem `~/.config/atena-sync/commands.pub` (aí o daemon descarta em silêncio) |
| `o PC recusou …` com motivo do daemon | ação desconhecida ou `notify-send`/D-Bus ausente na sessão do PC |
| Resposta leva ~1 s mesmo com a rede boa | é o poll do daemon; ajuste `ATENA_SYNC_INBOX_POLL_MS` no PC (piso 250) |

## Licença

GPL-3.0-or-later, a mesma do monorepo — veja [`../LICENSE`](../LICENSE).
