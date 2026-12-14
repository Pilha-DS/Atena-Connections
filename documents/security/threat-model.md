# Security Core — modelo de ameaças

## 1. Ativos

- Chaves privadas de identidade dos dispositivos (Ed25519/X25519) e chave raiz da conta.
- Chaves de conteúdo `K_g` e capacidades de sucessão `T_g`.
- Conteúdo dos aplicativos, snapshots e blobs.
- Segredo de recuperação e material em claro do cofre.
- Autorizações, certificados, revogações, épocas e sequências.
- Credenciais de transporte (tokens de conta/daemon, senhas).

## 2. Adversários considerados

1. **Rede passiva/ativa:** observa, intercepta, replica ou reordena tráfego entre dispositivos, Sync e Hub.
2. **Hub/Sync malicioso ou comprometido:** tenta ler conteúdo, forjar autorização, omitir revogação, fazer rollback de versão/época ou substituir cofre.
3. **Dispositivo revogado/perdido:** tenta continuar escrevendo, recuperar gerações futuras ou se autoautorizar.
4. **Atacante local no dispositivo:** tenta ler arquivos de chaves, adulterar estado, proveniência ou replay de envelopes.
5. **Servidor fora do ar / falha de rede:** indisponibilidade de Hub ou Sync, entrega duplicada, reinício durante rotação.
6. **Usuário/relógio:** relógio local errado ou manipulado, tentativa de downgrade de perfil.

Fora de escopo: comprometimento do kernel/SO com acesso irrestrito à memória do processo, canal lateral físico, coerção do usuário e criptografia pós-quântica (a ser tratada em versão futura de suíte).

## 3. Ameaças e mitigações

| Ameaça | Mitigação implementada | Limite residual |
| --- | --- | --- |
| Leitura de conteúdo pelo Hub/Sync | Envelope v2 cifrado com `K_g`; envelopes de chave selados por HPKE aos dispositivos; Sync/Hub sem chaves privadas | Metadados (tamanho, frequência, ids de app/contrato) são visíveis |
| Forjar dispositivo ou grant | Autoridade raiz Ed25519 no cliente; certificados/grant assinados; clientes verificam contra raiz pinada; Hub não assina | Comprometimento da raiz no dispositivo autorizado permite forjar enquanto não revogada |
| Chave de canal do Sync abrir conteúdo | Contextos de transporte separados e rótulos de KDF distintos; chave de content selada a dispositivos | Comprometimento de dispositivo autorizado abre o que ele pode ler |
| Recuperar gerações além de uma | `T_g` separada de `K_g`; recuperação entrega só `K_{g+1}`; `AUTO_RECOVERY` sem `T_{g+1}` e consumo único | Quem obtém grant direto legítimo recebe `T_g` |
| Recuperação após 30 dias | Janela derivada da ativação assinada de `g+1`; estado verifica prazo | Relógio local manipulado pode atrasar expiração sem checkpoint confiável |
| Rollback de geração/época/versão | Contadores monotônicos assinados; rejeição de valores inferiores; cofre com versão monotônica | Servidor malicioso com todos os backups sem testemunha externa pode ocultar atualizações |
| Replay/reordenação | `opId`, sequência persistida, janela de duplicatas, AAD com contexto/geração | Estado local perdido/reinstalado exige re-pareamento |
| Adulterar `updatedAt`/origem/revisão/contrato | Assinatura canônica + AAD vinculam todos os campos; geração/revogação não dependem de relógio | LWW do conteúdo do próprio app continua sensível a relógio do app |
| Downgrade para plaintext | Perfil `LEGACY → MIGRATING → SECURE` monotônico; servidor e cliente recusam plaintext em `SECURE` | Dados ainda em `LEGACY` permanecem em claro por desenho |
| Coletar segredo do cofre no Hub | Segredo de 256 bits gerado e digitado localmente, nunca enviado; cofre cifrado com AES-256-GCM e AAD vinculando conta/versão | Perda do segredo e de todos os dispositivos torna dados irrecuperáveis |
| Força bruta no cofre | Segredo de alta entropia; passphrase opcional com Argon2id; rate limit e auditoria no Hub | Passphrase fraca depende do custo calibrado de Argon2id |
| Substituição/rollback de cofre | AAD + versão/época monotônica + hash; Hub recusa versão inferior; cliente valida revogações | Rollback completo do banco do Hub reduzido por checkpoints/testemunhas |
| Revogação offline | Rotação antecipada remove acesso futuro; peers/servidores recusam escrita após época conhecida | Dispositivo offline mantém dados já obtidos; não há apagamento remoto |
| Extração local de chaves | Android Keystore envolve chave de armazenamento; JVM usa arquivo atômico `0600` com SPI de keyring | JVM/Linux sem hardware não garante não exportação; SO comprometido vence |
| Nonce reutilizado | Prefixo aleatório persistido + contador monotônico reservado antes do uso; estado autenticado | Perda total do estado sem restauração segura exige nova chave/geração |
| Rotação concorrente | Propostas/commits assinados com ordem total determinística e idempotência por `opId` | Perdedores ficam somente leitura e precisam reconciliar dados não confirmados |
| Cliente antigo sobrescrevendo stream seguro | Perfil e versão validados pelo servidor; `SECURE` recusa push legado | Cliente antigo pode ler cópia legada que ainda exista localmente |

## 4. Limitações de plataforma

- **Android:** Keystore é usado quando disponível; em aparelho sem hardware seguro a chave pode ser protegida por software, com garantia menor. API mínima 26.
- **JVM/Linux:** arquivo atômico com permissão `0600`, diretório privado e SPI para protetor do sistema (ex.: keyring). Sem hardware, não há não exportação equivalente ao Keystore forte.
- **Rollback físico:** sem armazenamento resistente a rollback/testemunha externa, um atacante com acesso ao sistema de arquivos pode restaurar snapshot antigo do estado; contadores autenticados e testemunhas opcionais reduzem, mas não eliminam esse risco.
- **Relógio:** decisões de segurança não dependem de `updatedAt`; prazos de 60/30 dias dependem do relógio de segurança local e de checkpoint quando disponível.

## 5. Riscos residuais aceitos

- Revogação offline não apaga dados já descriptografados.
- Dispositivo autorizado comprometido pode ler o que pode abrir e, sob política universal, aprovar novos dispositivos.
- Hub/Sync observam metadados de tráfego e armazenamento.
- Usuário sem segredo de recuperação e sem dispositivo autorizado perde definitivamente o acesso.
- Dados `LEGACY` permanecem em claro até migração explícita aprovada.

## 6. Cobertura de testes

Os testes automatizados do módulo de segurança, SDK, Hub e Sync cobrem: rotação por 60 dias e por evento; isolamento de rede; recuperação V1→V2, bloqueio V1→V3 e V3→V2, janela de 30 dias e consumo único; proveniência e adulteração; perda de múltiplas gerações; revogação e autoautorização; política efetiva; isolamento de contextos e transporte; cofre (criação, atualização, 2FA, segredo, rollback, substituição); concorrência de rotação; replay/rollback/downgrade; migração de dados; e vetores/compatibilidade das primitivas BouncyCastle.
