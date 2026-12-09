# Atena — layout e cores

Este documento é a **fonte da verdade** da identidade visual do ecossistema
Atena. Todo app tocado pelo Atena usa o **âmbar** como cor principal e segue as
regras de layout daqui. O padrão de cada projeto/fork continua valendo para o
que for específico dele; esta especificação só define o que é comum ao
ecossistema.

> Regra de ouro: o âmbar é a assinatura do Atena, não o papel de parede. Ele
> aparece para **chamar atenção**, no máximo uma vez por bloco de tela. O resto
> é preto, branco e cinza.

---

## 1. Paleta

### 1.1 Base (preto/branco)

A base existe para o âmbar saltar. O fundo nunca é preto puro — exceto no modo
OLED, que é escolha do usuário.

| Token | Escuro | Claro | Para que serve |
| --- | --- | --- | --- |
| `fundo` | `#101218` | `#FCFCFC` | fundo da janela |
| `conteudo` | `#07080B` | `#FFFFFF` | área de conteúdo (a mais profunda no escuro) |
| `superficie` | `#191C24` | `#EFF0F1` | cartão, campo, cabeçalho de toast |
| `superficie.alta` | `#21242D` | `#E4E6E9` | item elevado, hover, popover |
| `texto` | `#E8F0F1` | `#232629` | texto principal |
| `texto.suave` | `#8D9EA3` | `#5A5E63` | texto secundário, metadado |
| `linha` | branco 15% | preto 14% | divisor de 1 px |

Contraste: `texto` sobre `fundo` no escuro fica em **13:1**; `texto.suave` em
**6,7:1**. Nenhum dos dois precisa de negrito para ser lido.

### 1.2 Âmbar (a cor do Atena)

O âmbar é quente e puxa para o dourado. Ele tem dois pesos porque o mesmo hex
não funciona no escuro e no claro.

| Token | Escuro | Claro | Para que serve |
| --- | --- | --- | --- |
| `ambar` | `#F0B429` | `#8A5A00` | ícone ativo, texto de destaque, foco, ação primária |
| `ambar.claro` | `#F5C86B` | `#A06A00` | hover de link/ícone, detalhe sobre superfície |
| `ambar.profundo` | `#8A5A00` | `#8A5A00` | seleção/preenchimento com texto branco |
| `ambar.suave` | `#F0B429` a 12–18% | `#8A5A00` a 10–14% | fundo de chip, linha selecionada, faixa de destaque |
| `sobre.ambar` | `#101218` | `#FFFFFF` | texto/ícone em cima do âmbar |
| `sobre.ambar.claro` | `#101218` | `#101218` | texto em cima do âmbar claro |

Contraste conferido:

- `#F0B429` sobre `#101218`: **10,0:1** — pode ser texto, ícone e foco.
- `#101218` sobre `#F0B429`: **10,0:1** — texto escuro no preenchimento âmbar.
- `#8A5A00` sobre `#FCFCFC`: **5,8:1** — o âmbar de texto no tema claro.
- Branco sobre `#8A5A00`: **5,9:1** — seleção e preenchimento profundo.

No tema claro, **nunca** use `#F0B429` como texto ou ícone sobre branco (1,8:1).
Lá o âmbar claro só vale como **preenchimento** com texto escuro.

### 1.3 Cores semânticas

Cada uma tem um único significado. Não troque uma pela outra para "combinar com
a tela".

| Cor | Escuro | Claro | Uso permitido |
| --- | --- | --- | --- |
| **Vermelho** | `#E35656` | `#B3261E` | erro, falha, ação temerária (apagar, desconectar, sobrescrever) |
| **Amarelo** | `#D8D24A` | `#6F6A00` | aviso, problema médio/simples, erro operacional recuperável |
| **Cinza** | `#8D9EA3` | `#5A5E63` | tudo que é comum: texto secundário, divisor, estado neutro |
| **Verde** | `#3DDC97` | `#1E7D4E` | sucesso, concluído, sincronizado, saudável |
| **Âmbar** | `#F0B429` | `#8A5A00` | destaque, marca, ação principal, seleção, foco |
| **Preto/branco** | `#101218` / `#E8F0F1` | `#232629` / `#FCFCFC` | base e contraste do âmbar |

Contraste: vermelho **5,1:1** (escuro) / **6,4:1** (claro); amarelo **10,6:1** /
**4,8:1**; verde **10,6:1** / **5,0:1**.

O amarelo de aviso é de propósito mais **limão** (matiz ~57°) que o âmbar
(~42°). Se os dois aparecerem juntos, o usuário distingue "atenção" de "Atena"
pela matiz, não só pelo texto.

### 1.4 Proibido

- Âmbar como fundo de tela inteira, cabeçalho ou barra lateral.
- Borda âmbar em volta de cartão comum. Cartão comum usa degrau de superfície,
  não borda colorida.
- Âmbar para erro, aviso ou sucesso — essas três têm cor própria.
- Texto branco sobre `#F0B429` (1,6:1).
- `#F0B429` como texto no tema claro.
- Dois preenchimentos saturados disputando a mesma dobra (âmbar + vermelho, âmbar
  + verde). Um destaque por tela.
- Vermelho fora de ação temerária/erro. Excluir é vermelho; "cancelar" é cinza.

---

## 2. Como o âmbar aparece

O âmbar é aplicado em **fios e detalhes**, não em blocos.

| Elemento | Tratamento |
| --- | --- |
| Ação primária | preenchimento âmbar com `sobre.ambar`; **uma** por tela |
| Ação secundária | superfície + texto normal; sem âmbar |
| Ação destrutiva | vermelho (texto ou contorno), nunca âmbar |
| Item selecionado | texto/ícone âmbar + fundo `ambar.suave` (12–18%) |
| Foco de teclado | anel de 1 px âmbar |
| Indicador de progresso/ativo | barra fina (2–3 px) âmbar |
| Ícone de marca | âmbar; ícones comuns seguem `texto`/`texto.suave` |
| Link | `ambar.claro`; no claro, `ambar` profundo |
| Toast/aviso | âmbar só no título de urgência; o corpo continua neutro |
| Gráfico | séries semânticas (verde/vermelho/amarelo) + cinza; o âmbar fica para a série "Atena" |

### Regra do fio de âmbar

1. **1 px** para foco e divisor de destaque.
2. **2–3 px** para progresso, sublinhado de aba ativa e marcador de seleção.
3. **12–18%** de opacidade para qualquer preenchimento suave.
4. Preenchimento sólido âmbar só em botão primário, chip ativo e selo pequeno.

### Hierarquia de uma tela

1. O conteúdo é a maior área: preto/branco + cinza.
2. O âmbar marca **onde olhar agora**: ação principal, item atual, foco.
3. Vermelho aparece só quando algo deu errado ou vai apagar dado.
4. Amarelo aparece só quando o usuário precisa decidir por causa de um risco.
5. Verde aparece só para confirmar que algo terminou bem.

---

## 3. Layout

### 3.1 Grade e espaçamento

- Unidade base: **4 px**. Use a escala `4, 8, 12, 16, 24, 32, 48`.
- Padding de cartão: **12–16 px**. Respiro entre grupos: **16–24 px**.
- Altura de linha de lista: **36–40 px** no desktop, **48 px** no toque.
- Conteúdo nunca encosta na borda: mínimo **12 px** (janela pequena) ou
  **24 px** (janela grande).

### 3.2 Cantos

| Elemento | Raio |
| --- | --- |
| Cartão, popover, toast | 10 px |
| Campo, botão | 8 px |
| Chip, pílula, selo | 999 px (pílula) |
| Barra de progresso | 999 px |

Não misture 4 px e 16 px na mesma tela. O projeto que já tem raio próprio
(Agenda, Jotter, Docs) mantém o dele; a regra é **ser consistente dentro da
tela**.

### 3.3 Elevação

- No tema escuro **não há sombra**: a elevação é um degrau de superfície
  (`fundo` → `superficie` → `superficie.alta`).
- Sombra só em elemento flutuante de verdade: toast, popover, menu, janela sem
  moldura (popup da Agenda).
- Borda de 1 px só quando o degrau de superfície não basta (divisor de tabela,
  contorno de campo). A borda é neutra, nunca âmbar.

### 3.4 Janelas

| Tipo | Regra |
| --- | --- |
| App comum (Docs, Jotter, Sync, Hub no navegador) | janela do sistema, cabeçalho neutro, conteúdo respirando |
| Popup (Agenda no painel) | sem moldura do sistema, cantos próprios, fecha com `Esc`/clique fora |
| Widget (Plasma 6) | sem fundo próprio no painel; destaque só no hover; dados vêm do app |
| Launcher (@Search) | superfície escura, busca no topo, resultado selecionado com âmbar suave |
| Admin web (Hub) | barra lateral com uma tela por assunto; tabelas densas dentro do cartão |

### 3.5 Uma tela, um assunto

Vale para todo app do ecossistema e para o Hub no navegador: **uma tela responde
a uma pergunta**. Se a resposta exige dois assuntos, são duas telas com
navegação entre elas — não uma página longa com tudo empilhado.

- A navegação declara os destinos (barra lateral, rail, abas). O item atual fica
  âmbar com fundo `ambar.suave` e marcador de 2 px; os outros são cinza.
- O cabeçalho da tela traz o nome, **uma** linha explicando o assunto e no
  máximo as ações daquele assunto. A ação primária (âmbar) aparece uma vez.
- O corpo é feito de cartões; cada cartão é um subassunto, com um número curto
  de linhas ou uma tabela. Se o cartão precisa de mais de ~6 linhas de
  explicação, ele virou tela.
- O que não couber vai para uma tela própria, linkada a partir da que ficou
  grande. Nunca esconda o resto atrás de um scroll infinito.
- Resumo mostra **números**, não dados brutos: quem quer o detalhe abre a tela
  daquele número.
- Um formulário grava e volta para a tela do assunto (POST-redirect-GET); o
  resultado aparece como aviso, e recarregar não reenvia nada.
- Teclado e toque: o mesmo conteúdo, com a navegação virando faixa horizontal no
  celular. Não existe versão "simplificada" com menos destinos.

No Hub a divisão é: site público (`/`, `/como-funciona`, `/ferramentas`,
`/conectar`, `/protocolo`, `/sobre`), conta do usuário (`/conta`,
`/conta/aparelhos`, `/conta/tokens`, `/conta/apps`) e administração (`/admin`,
`/admin/contas`, `/admin/dispositivos`, `/admin/atividade`, `/admin/streams`,
`/admin/armazenamento`, `/admin/tokens`, `/admin/tokens-clientes`).

### 3.6 Tipografia

- Fonte do sistema (Segoe UI, Inter, Noto Sans, fonte do Plasma). Não embuta
  fonte só para o Atena.
- Corpo **13–14 px**; secundário **12 px**; título de tela **18–22 px**.
- Peso: 400 no corpo, 500 em rótulo, 600 em título. Nada de 700 no corpo.
- Caixa alta só em rótulo de tabela/etiqueta pequena, com `letter-spacing`
  leve.

---

## 4. Onde a cor nasce

Uma cor, uma fonte. Ninguém duplica hex em arquivo de tela.

| Superfície | Fonte da cor | Como o âmbar chega |
| --- | --- | --- |
| KDE / apps que leem `kdeglobals` | `kde/configs/files/data/color-schemes/AtenaDark.colors` | `General/AccentColor` + `Colors:Selection` |
| Agenda Linux + widget | `kdeglobals`; fallback em `ui/theme/Theme.kt` | accent do esquema; fallback `#F0B429` |
| Jotter Linux | `kdeglobals`; fallback canônico em `ui/theme/KdePalette.kt` | accent do esquema; fallback `#F0B429` |
| Docs | `kdeglobals`; fallback em `ui/theme/KdePalette.kt` | accent do esquema; fallback `#F0B429` |
| Atena Sync Linux | `kdeglobals`; fallback em `ui/theme/Theme.kt` | accent do esquema; fallback `#F0B429` |
| Agenda Android | `app/src/main/res/values/colors.xml` (override do Fossify) | `default_primary_color`, `you_primary_color` |
| Jotter Android | `ui/theme/Color.kt` + `Theme.kt` | esquema âmbar; "Cores dinâmicas" é opt-in |
| Atena Sync Android | `res/values/colors.xml` | `accent`, `on_accent` |
| Atena Hub | `Style.kt` (tokens + layout, um arquivo) | links, item ativo e ação primária em âmbar |
| @Search (Vicinae) | tema embutido "Vicinae Inkwell" + tema "System" | já é areia/âmbar; System segue o `kdeglobals` |
| Logseq | `src/main/frontend/shui/colors.css` | família de acento âmbar |
| Atena Archive | `res/values/colors.xml` | `color_primary` padrão |
| Atena Keyboard | `res/values*/colors.xml` | highlight/accent padrão |
| Oinkoin (Atena Gastos) | `lib/theme/atena-palette.dart` | esquema âmbar padrão; "System" e a imagem mensal são opt-in |

Regra para fork: mexa só no valor padrão. Tema escolhido pelo usuário continua
mandando. Não reescreva a paleta do upstream.

---

## 5. Checklist antes de subir uma tela

- [ ] A tela responde a **uma** pergunta só? Se não, o resto virou outra tela?
- [ ] Existe **no máximo um** destaque âmbar na dobra?
- [ ] Erro está vermelho, aviso amarelo e sucesso verde — sem âmbar no meio?
- [ ] O âmbar está em fio/detalhe, não em bloco grande?
- [ ] No tema claro, o âmbar de texto é o `#8A5A00`?
- [ ] Texto sobre âmbar é escuro (`#101218`), não branco?
- [ ] A tela funciona com o âmbar removido? (se não, a informação está dependendo
      só da cor — use ícone ou texto também)
- [ ] A borda do cartão comum é neutra ou inexistente?
- [ ] O projeto compila com o comando dele?

---

## 6. Créditos

Cada app é um fork com sua própria licença e autoria. Esta especificação não
altera créditos nem licença; ela só define o padrão visual do incremento Atena
por cima do projeto original.
