# atena-mcp no servidor (Kubernetes)

Como dar as notas e a agenda do hub ao Jarvis que roda no pod. O Jarvis em si
continua sendo o descrito em
[`PersonalJarvis/deploy/k8s`](../../PersonalJarvis/deploy/k8s): aqui só entra a
ponte, por cima da mesma imagem.

São duas peças: o binário **dentro** da imagem (uma imagem derivada) e um
`mcp.json` **no volume** dizendo ao Jarvis para chamá-lo.

## 1. Imagem derivada

O `deploy/Dockerfile` desta pasta parte da imagem do Jarvis e instala o
`atena-mcp` em `/app`, de onde o app já roda. Build com esta pasta como
contexto:

```bash
cd atena-mcp
docker build -f deploy/Dockerfile -t SEU_REGISTRO/jarvis:6.1.1-atena .
docker push SEU_REGISTRO/jarvis:6.1.1-atena
```

Sem registry (k3s), importe em cada nó:

```bash
docker save SEU_REGISTRO/jarvis:6.1.1-atena | sudo k3s ctr images import -
```

A tag base vem de `ARG JARVIS_IMAGE`. Se você já reconstrói a imagem do Jarvis
com outra tag, passe a sua: `--build-arg JARVIS_IMAGE=SEU_REGISTRO/jarvis:6.1.1`.

## 2. O Deployment usa a imagem derivada

```bash
cd PersonalJarvis/deploy/k8s
kustomize edit set image jarvis=SEU_REGISTRO/jarvis:6.1.1-atena
kubectl apply -k .
```

## 3. URL e token entram pelo Secret

O Deployment já usa `envFrom: secretRef: jarvis-secrets`, então **toda** chave
do Secret chega ao pod — e ao processo filho. Recrie o Secret com as duas
novas (sem perder as que já estão lá):

```bash
kubectl -n jarvis get secret jarvis-secrets -o json \
  | jq -r '.data | to_entries[] | "\(.key)=\(.value | @base64d)"' > /tmp/jarvis.env

printf 'ATENA_HUB_URL=%s\n' 'http://atena-hub.local:8080' >> /tmp/jarvis.env
printf 'ATENA_HUB_TOKEN=%s\n' 'COLE_O_TOKEN' >> /tmp/jarvis.env

kubectl -n jarvis create secret generic jarvis-secrets \
  --from-env-file=/tmp/jarvis.env --dry-run=client -o yaml \
  | kubectl apply -f -
shred -u /tmp/jarvis.env
```

`ATENA_HUB_URL` aponta para onde o **pod** alcança o hub — o nome do Service no
cluster, não `127.0.0.1`. Se o hub ainda não está no cluster, o endereço LAN
serve, desde que o pod alcance a máquina.

## 4. O mcp.json vai para o volume, não para a imagem

`JARVIS_DATA_DIR` é `/app/data`, e o app lê `$JARVIS_DATA_DIR/mcp.json`. O
volume é o lugar certo: o token fica fora do arquivo, e o ajuste não exige
republicar imagem.

```bash
kubectl -n jarvis exec deploy/jarvis -- \
  sh -c 'cat > /app/data/mcp.json' < atena-mcp/deploy/mcp.json
kubectl -n jarvis rollout restart deployment/jarvis
kubectl -n jarvis rollout status deployment/jarvis
```

O `command` é `/app/bin/atena-mcp` (caminho absoluto, dentro do `PATH` da
imagem base). Nada de url nem token ali: o filho herda o ambiente do pod.

## 5. Conferir antes de confiar

```bash
kubectl -n jarvis exec deploy/jarvis -- atena-mcp --check
```

Espera-se `conexão: ok` e a contagem de notas. Se falhar com "não respondeu",
o pod não alcança o hub: teste com `kubectl -n jarvis exec deploy/jarvis --
curl -sS "$ATENA_HUB_URL/api/v1/tools"` (401 é bom sinal: chegou e o token que
está errado; timeout é rede).

Depois disso, no chat do Jarvis:

> Jarvis, confere o status do hub de notas.

A resposta vem do `hub_status` — se o Jarvis falar que não conhece essa
ferramenta, o `mcp.json` não foi lido (caminho errado ou MCP desativado).

## Notas

- **Não escale o pod.** O `mcp.json` fica no PVC e o Jarvis é SQLite
  single-writer; duas réplicas brigam pelo mesmo arquivo.
- **O token tem poder total** sobre as notas e a agenda da conta. Ele mora só
  no Secret (e é herdado pelo filho); não o coloque no `mcp.json`.
- **Atualizar a ponte** é republicar a imagem derivada com nova tag e apontar o
  kustomization. O `mcp.json` no volume não muda.
- **Remover** a ponte é apagar a entrada `atena-hub` de `/app/data/mcp.json` e
  reiniciar o Deployment; a imagem pode ficar.
