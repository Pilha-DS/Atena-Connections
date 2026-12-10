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

Por baixo, três rotas do hub:

| Rota | Uso aqui |
| --- | --- |
| `GET /api/v1/tools/jotter/notes[/{uuid}]` | leitura (busca, `limit` 1–500) |
| `POST /api/v1/sync` | escrita de nota; é o stream do Jotter, com LWW |
| `POST /api/v1/tools/agenda/sync` | leitura e escrita de eventos |

Autenticação: `Authorization: Bearer <token>`, sempre. O token aparece no log do
container do hub na primeira subida.

## Requisitos

- Python 3.11 ou mais novo.
- Um Atena Hub acessível e o token dele.
- Jarvis 6.x, que carrega servidores MCP de `mcp.json`.

Rede só na instalação (o `pip` busca o SDK do MCP). O uso em si não depende de
internet, só do hub.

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

## No servidor

O Jarvis que roda no Kubernetes usa a mesma ponte, dentro da imagem dele. O
passo a passo (imagem derivada, Secret e `mcp.json` no volume) está em
[`deploy/README.md`](deploy/README.md).

## Estrutura

```
atena-mcp/
├── src/atena_mcp/
│   ├── config.py    fonte da URL/token (ambiente, depois arquivo)
│   ├── hub.py       cliente HTTP do hub (rotas, erro legível, sem retry)
│   ├── times.py     epoch ms ↔ ISO 8601, dia inteiro, fuso local
│   └── server.py    servidor MCP: as sete ferramentas + --check
├── tests/           testes offline, com um hub falso em thread
├── deploy/          imagem derivada e mcp.json do pod
├── install.sh       instala/atualiza/remove no $HOME
└── mcp.json.example
```

## Testes

Não tocam na rede: sobem um hub falso e conferem o contrato (nomes em camelCase,
cursor no create, dia inteiro no fuso local, merge do update).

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

## Licença

GPL-3.0-or-later, a mesma do monorepo — veja [`../LICENSE`](../LICENSE).
