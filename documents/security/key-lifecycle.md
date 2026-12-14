# Security Core — ciclo de chaves e recuperação entre gerações

## 1. Política de rotação

- Prazo padrão: **60 dias** contados da ativação da geração no contexto, definido pela política interna versionada do Security Core. O aplicativo não configura esse prazo.
- Rotação antecipada apenas em eventos de segurança: revogação de dispositivo, violação de integridade comprovada, suspeita reportada por fluxo autorizado, mudança de política que afete o contexto ou falha crítica de verificação criptográfica.
- Falha de rede, Hub/Sync indisponível, atraso de entrega ou erro de transporte **não** disparam rotação antecipada.
- Cada contexto tem ciclo independente; a rotação é automática e transparente ao desenvolvedor.

## 2. Separação `K_g` / `T_g`

Cada geração `g` tem dois segredos aleatórios independentes:

| Elemento | Uso | Quem recebe |
| --- | --- | --- |
| `K_g` | Chave AES-256-GCM do envelope de dados | Grant direto, pareamento e recuperação automática |
| `T_g` | Capacidade de sucessão; abre apenas `R_{g→g+1}` | Grant direto e pareamento |

O registro de recuperação `R_{g→g+1}` contém `K_{g+1}` e metadados assinados (`contextId`, `g`, `g+1`, `keyId`, ativação e janela de validade), cifrados com chave derivada de `T_g` por HKDF-SHA256 (`atena/v2/recovery-link`) e AEAD AES-256-GCM. AAD vincula todos os metadados, emissor e janela.

### Consequências verificáveis

- V1 com `T_1` abre `R_{1→2}` e obtém `K_2`: **V1 recupera V2**.
- A recuperação entrega somente `K_2`, sem `T_2`: **V1 não abre `R_{2→3}` e não recupera V3**.
- V3 não deriva V2 nem V1 por renovação; chaves antigas só existem se recebidas por grant/pareamento legítimo ou retidas localmente.
- `R_{g→g+1}` é consumido uma única vez por dispositivo/contexto e o consumo é persistido. Reexecução após interrupção retoma o estado sem reaplicar a transição.
- A janela é de **30 dias após a ativação assinada de `g+1`**, versionada junto à política. Após expirar, a recuperação automática é recusada.
- Perder duas ou mais gerações exige novo pareamento autorizado ou recuperação manual.

## 3. Keyring e distribuição

Cada contexto mantém um keyring versionado de gerações. Um dispositivo autorizado que possui a geração corrente gera `K_{g+1}` e `T_{g+1}` e cria:

1. `R_{g→g+1}` selado com `T_g`;
2. um envelope de chave por dispositivo ainda autorizado, contendo `K_{g+1}` + `T_{g+1}` (grant direto);
3. um commit assinado de rotação com a nova geração e ativação.

Fluxo de distribuição:

1. O autorizador verifica certificado, grant e época de revogação do destinatário.
2. Cria o envelope de chave com HPKE auth (`X25519 + HKDF-SHA256 + AES-256-GCM`), assinado por Ed25519. AAD vincula `contextId`, geração, `keyId`, destinatário, emissor, `grantId`, proveniência, época e validade.
3. O destinatário verifica assinatura, certificado, autorização, época, AAD e só então abre com sua X25519 privada.
4. Em revogação, o dispositivo perde autorização, deixa de receber envelopes e os contextos afetados agendam rotação antecipada.
5. Envelopes e registros são opacos para Sync e Hub, que apenas os armazenam/encaminham.

## 4. Proveniência da chave

Cada chave local tem proveniência persistida e vinculada ao grant/AAD:

| Proveniência | Recebe | Pode ler | Pode recuperar próxima geração | Pode escrever corrente |
| --- | --- | --- | --- | --- |
| `PAIRING_DIRECT` | `K_g` + `T_g` | Sim | Sim, uma geração | Sim |
| `DIRECT_GRANT` | `K_g` + `T_g` | Sim | Sim, uma geração | Sim |
| `AUTO_RECOVERY` | somente `K_{g+1}` | Sim (histórico permitido) | Não | Não (`syncAllowed = false`) |
| `SNAPSHOT_SYNC` | sem chave | Só com chave local existente | Herda a chave local | Herda a chave local |

Alterar metadados de proveniência invalida assinatura/AAD. Mesmo com estado local adulterado, `T_{g+1}` continua ausente e `R_{g+1→g+2}` não abre. `AUTO_RECOVERY` nunca gera novo direito de sucessão.

## 5. Concorrência de rotação

- Cada tentativa tem `attemptId`, `opId`, emissor, geração alvo, base, época de autoridade e assinatura.
- O Core registra a proposta, coleta propostas concorrentes e resolve por ordem total determinística: maior época de autoridade; empate por menor `issuerId`; empate por menor `attemptId`.
- Só uma tentativa pode ser confirmada como geração corrente. Propostas perdedoras ficam somente leitura; dados ainda não confirmados são reconciliados e resselados com a chave vencedora antes de aceitos.
- Retransmissões, duplicatas, troca de transporte e reinício durante a tentativa são idempotentes por `opId`.
- A troca direta entre pares funciona offline em relação ao Hub e fica enfileirada para entrega posterior.
- O commit vencedor não depende da disponibilidade do Hub. Um takeover usa a época de autoridade e o prazo versionado da política, nunca o relógio do Hub como única prova.

## 6. Anti-replay, anti-rollback e downgrade

- `opId` repetido é idempotente (mesmo resultado) ou rejeitado se o conteúdo divergir.
- Sequência por remetente/contexto e janela de duplicatas são persistidas.
- Geração, época de autoridade/revogação e versão são monotônicas e assinadas. Envelope com valor inferior ao mínimo conhecido é rejeitado.
- Depois do perfil `SECURE`, plaintext e envelopes com versão/perfil inferior são recusados pelo cliente e pelo servidor.
- Metadados de segurança não participam do LWW do app: geração e época são decididas por contadores assinados, não por `updatedAt`.
- Chaves antigas decodificam apenas histórico permitido; não selam snapshots novos.

## 7. Dispositivos offline e revogação

- Dispositivo offline mantém as chaves que recebeu e lê o histórico permitido.
- Ao reconectar, recebe primeiro certificados, revogações e épocas mais recentes; só depois aceita envelopes/chaves novas.
- Revogação vale imediatamente em quem a receber. Escritas de identidade revogada são rejeitadas por peers e servidores que conhecem a época.
- Revogação offline não apaga conteúdo já descriptografado; a rotação antecipada limita o acesso a gerações futuras.

## 8. Relógio e prazos

O Security Core recebe um relógio injetável (`SecurityClock`) e um contador monotônico local. O prazo de 60 dias e a janela de 30 dias usam a ativação assinada da geração e o tempo do relógio de segurança; quando a plataforma oferece, um checkpoint de tempo do servidor com margem de desvio é combinado com o tempo monotônico. Um relógio local incorreto pode atrasar rotação por prazo, mas não rebaixa geração, não ressuscita credencial revogada e não altera épocas assinadas.
