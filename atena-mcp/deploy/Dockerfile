# syntax=docker/dockerfile:1.7
#
# Jarvis + atena-mcp, numa imagem só.
#
# O Jarvis roda a partir do pacote publicado; a ponte do hub é um pacote nosso,
# então ela entra por cima da imagem dele em vez de virar um segundo container.
# Um container a mais significaria um segundo endereço para configurar no
# mcp.json e um processo a mais para o Pod carregar — e a ponte é stdio, filha
# do próprio Jarvis, não um serviço.
#
# Contexto de build é esta pasta (atena-mcp/), porque só o pacote daqui entra:
#
#   docker build -f deploy/Dockerfile -t SEU_REGISTRO/jarvis:6.1.1-atena .
#
# A tag base precisa ser a mesma que o Deployment do Jarvis usa hoje.

ARG JARVIS_IMAGE=pilha-ds/jarvis:6.1.1
FROM ${JARVIS_IMAGE}

# O pip precisa escrever em /app, que é do usuário jarvis mas pertence ao root
# na imagem base; voltamos ao usuário sem privilégio logo depois.
USER root

COPY pyproject.toml README.md /tmp/atena-mcp-src/
COPY src /tmp/atena-mcp-src/src

# --target /app mantém tudo dentro do PROJECT_ROOT do app, e os console
# scripts caem em /app/bin — que já está no PATH da imagem base.
RUN python -m pip install --no-cache-dir --target /app /tmp/atena-mcp-src \
 && rm -rf /tmp/atena-mcp-src

USER jarvis

# O comando continua o da imagem base (launcher headless na 8000).
