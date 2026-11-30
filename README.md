# Órbita IDE

IDE agêntica local para Android + Termux. Interface 100% nativa em Java (sem Gradle, sem WebView no editor/chat) conectada a uma ponte Python local com agente de código, terminal PTY, Git, checkpoints atômicos, memória SQLite/MCP e suporte multi-provedor.

![Android API 26–34](https://img.shields.io/badge/Android-API%2026--34-111019?style=flat-square)
![UI Java Nativa](https://img.shields.io/badge/UI-Java%20Nativo-111019?style=flat-square)
![Bridge Python 3](https://img.shields.io/badge/Bridge-Python%203%20%2F%20Termux-111019?style=flat-square)
![Versão 1.0.10](https://img.shields.io/badge/versão-1.0.10-111019?style=flat-square)
![Licença GPL-3.0](https://img.shields.io/badge/licença-GPL--3.0-111019?style=flat-square)

<p align="center">
  <img src="docs/demo.gif" width="320" alt="Órbita IDE rodando no Android" />
</p>

<div align="center">
  <table>
    <tr>
      <td align="center">
        <img src="docs/print-dev.png" width="240" alt="Modo Dev" /><br />
        <sub><b>Modo Dev</b></sub>
      </td>
      <td align="center">
        <img src="docs/print-preview.png" width="240" alt="Prévia Local" /><br />
        <sub><b>Prévia Local</b></sub>
      </td>
      <td align="center">
        <img src="docs/print-modelos.png" width="240" alt="Provedores &amp; Cotas" /><br />
        <sub><b>Provedores &amp; Cotas</b></sub>
      </td>
    </tr>
  </table>
</div>

---

## Por que existe

Desenvolver direto no Android costuma significar alternar entre um terminal apertado no Termux, um editor improvisado e abas de navegador copiando código na mão. A Órbita junta o ciclo completo em um cliente nativo leve que conversa apenas com a ponte local no seu aparelho (`127.0.0.1:8766`), mantendo código, credenciais e histórico sob seu controle.

## Recursos

### Agente de código com controle explícito
- **Aprovações inline com diff:** edições de arquivo, commits, builds, testes e comandos de terminal geram um plano revisável antes da execução (com opção de aprovação automática nas configurações).
- **Checkpoints transacionais e rollback:** toda alteração feita pelo agente valida hash SHA-256, grava snapshots atômicos em SQLite e permite desfazer a última rodada (`chat.round.undo`) ou voltar o histórico e os arquivos juntos (`chat.rewind`).
- **Intervenção em voo (*steer*):** envie correções ou contexto extra enquanto o agente ainda está rodando, sem precisar cancelar a tarefa.
- **Subagentes paralelos:** execução concorrente de até 3 subagentes isolados com cancelamento individual.
- **Git worktrees:** criação e limpeza de worktrees isolados em `.orbita-worktrees/` para testar mudanças sem sujar a branch atual.
- **Regras por repositório:** suporte a instruções específicas do projeto via `ORBITA.md`.

### Ambiente Dev integrado
- **Arquivos:** navegador de projetos, leitura com numeração, busca por texto/regex, edição com controle otimista de versão, revisões, lixeira e compactação.
- **Terminal PTY real:** múltiplas sessões interativas rodando no Termux com histórico, envio de sinais (`SIGINT`/stop) e redação automática de segredos na saída.
- **Git nativo:** status, diff (staged/unstaged), stage seletivo, troca/criação de branches, commit e sync.
- **Prévia local:** WebView restrita a servidores em `127.0.0.1` com detecção de porta e captura de tela direto para o chat.

### Multi-provedor e modelos independentes
- **Chat e Dev desacoplados:** escolha um provedor/modelo rápido para o Chat e outro para engenharia no modo Dev, sem roteamento oculto.
- **OpenAI-compatible (BYOK):** conecte qualquer endpoint `/v1/chat/completions` + `/v1/models` (OpenRouter, Groq, DeepSeek, Ollama, servidores locais, etc.) com streaming SSE e reconstrução de `tool_calls`.
- **Catálogo `models.dev` offline:** importe provedores com 1 toque sem caçar Base URL; modelos exibem janela de contexto, tags de `Raciocínio`/`Tools` e estimativa de custo a partir de um cache local sincronizado em background.
- **Google OAuth + failover:** suporte a múltiplas contas Google (PKCE S256), níveis de raciocínio, barras de cota e failover automático em HTTP 429.

### Monitor de contexto e compactação
- **Medição real + fallback:** extrai `usageMetadata` (Google) e `usage` via SSE (OpenAI-compatible), com estimativa aproximada (`~`) quando o endpoint não reporta tokens.
- **Janela de contexto precisa:** precedência `manual > /models > provedor > models.dev > tabela conhecida > 128k`, com alerta visual na barra e detalhamento por turno/sessão.
- **Compactação de histórico:** resume turnos antigos em um bloco técnico estruturado preservando as mensagens recentes.

### Memória técnica local e MCP
- **Motor SQLite WAL isolado por escopo:** busca híbrida combinando FTS5 (BM25), embeddings densos 128d em Python puro, Reciprocal Rank Fusion (RRF), decaimento temporal e grafo de entidades.
- **MCP (`stdio`):** servidor MCP embutido para o motor de memória e cliente JSON-RPC 2.0 para conectar servidores MCP externos.

---

## Arquitetura

```text
┌────────────────────────────────────────────────────────────────────┐
│                   Android Nativo (Java / API 26–34)                │
│  MainActivity -> OrbitAssistantController -> OrbitAssistantView    │
│    • Chat / Modo Dev (Markdown, timeline, aprovações, checkpoints) │
│    • Arquivos / Terminal PTY / Git / Prévia loopback (WebView)     │
│    • OrbitModelPicker / OrbitProviderEditor / OrbitContextSheet    │
│    • OrbitAssistantBridge (Bearer cifrado no AndroidKeyStore)      │
└─────────────────────────────────┬──────────────────────────────────┘
                                  │ HTTP Loopback (127.0.0.1:8766)
                                  │ POST /v1/orbita/<action> + SSE
┌─────────────────────────────────▼──────────────────────────────────┐
│                     Bridge Python (Termux / Local)                 │
│  orbita_server.py -> LocalEngine -> AgentRunner                    │
│    • WorkspaceOps (Arquivos, PTY, Git, Builds, Preview)            │
│    • AgentCheckpoints (Diff, escrita atômica, rollback/rewind)     │
│    • Provedores (OpenAI-compat, Google OAuth, models.dev, tokens)  │
│    • OrbitMemory (SQLite WAL + FTS5 + Embeddings 128d + MCP)       │
└────────────────────────────────────────────────────────────────────┘
```

A execução é durável: jobs, eventos incrementais, recibos de idempotência e checkpoints ficam em SQLite WAL, permitindo retomar o estado após quedas ou reinícios da ponte.

---

## Segurança

- **Somente loopback:** a ponte aceita conexões apenas em `127.0.0.1` e bloqueia requisições cross-site (`Origin` e `Sec-Fetch-Site`).
- **Autenticação cifrada:** o token `Bearer` fica em `bridge.token` (`0600`) no Termux e é armazenado no Android cifrado com AES-GCM via `AndroidKeyStore`.
- **Rede e backup restritos:** `allowBackup="false"` e tráfego HTTP cleartext bloqueado globalmente pelo `network_security.xml`, liberando apenas `localhost`, `127.0.0.1` e `::1`.
- **Proteção de filesystem:** validação contra path traversal, symlinks escapando do escopo e leitura/escrita acidental em arquivos sensíveis (`.env`, `.git`, keystores e credenciais).
- **Anti-SSRF:** `web_fetch` e downloads bloqueiam IPs privados/locais tanto na URL inicial quanto após resolução DNS e redirecionamentos.

---

## Início Rápido

### Pré-requisitos
- Android 8.0+ (API 26 ou superior)
- [Termux](https://termux.dev/)

### 1. Instale o APK
Baixe o APK na aba [Releases](https://github.com/andr3y-real/orbita-ide/releases) e instale no aparelho.

### 2. Conecte o Termux
Abra a Órbita, avance até a etapa **Termux**, toque em **Copiar comando** e cole no terminal. Você também pode executar o comando diretamente.

```bash
curl -fsSL https://raw.githubusercontent.com/andr3y-real/orbita-ide/v1.0.10/install.sh | bash -s -- --allow-app
```

O instalador baixa a ponte da versão do APK, instala Python e Git se estiverem faltando e abre a Órbita quando a conexão local estiver pronta. Se o Android não abrir o app, use o link ou o JSON exibido no Termux em **Pareamento manual**.

### 3. Configure a IA
Em **Provedores**, importe um provedor do models.dev, informe uma Base URL compatível com OpenAI ou conecte sua conta Antigravity pelo navegador. Você também pode ir direto para a IDE. Os modelos de Chat e Dev podem ser escolhidos separadamente.

Se a ponte cair, a Órbita continua na IDE e oferece a opção de religá-la. O instalador acima usa `--allow-app` para habilitar a integração no Termux. Na primeira vez que você tocar em **Sim, religar**, o Android pode pedir a permissão da Órbita para executar o comando. Em instalações antigas com a integração desativada, toque em **Ativar automático** e cole o comando no Termux uma vez.

### Instalação a partir de um checkout

Na raiz de um checkout da Órbita, rode `bash install.sh` para usar o código dessa pasta. Passe `--allow-app` para habilitar a integração no Termux. O instalador registra o caminho para que a recuperação funcione de qualquer sessão do Termux.

Opções úteis para quem inicia a ponte pelo `bridge/orbita_server.py`.

| Flag | Padrão | Descrição |
| --- | --- | --- |
| `--port` | `8766` | Porta local da ponte (também aceita `ORBITA_PORT`) |
| `--state` | `~/.local/share/orbita-ide/state` | Diretório de bancos SQLite, caches e token |
| `--root` | Checkout da Órbita | Adiciona uma raiz permitida para workspaces (pode ser repetida) |
| `--export-pairing` | — | Exporta JSON de pareamento e encerra |

---

## Compilando do Zero (sem Gradle)

O cliente Android é compilado diretamente com a toolchain de linha de comando (`aapt2`, `ecj.jar`, `d8.jar`, `apksigner.jar` e `android.jar`) — funciona inclusive dentro do próprio Termux.

### Compilação de teste (sem assinatura de release)
```bash
bash android-native/build-apk.sh --compile-only
```

### Build assinado
Configure as credenciais de assinatura via variáveis de ambiente ou em `~/.config/orbita-ide-build/credentials.json`:

```json
{
  "ORBITA_IDE_SIGNING_KEY": "/caminho/para/sua-chave.p12",
  "ORBITA_IDE_KS_PASS": "senha-da-keystore",
  "ORBITA_IDE_KEY_PASS": "senha-da-chave",
  "ORBITA_IDE_KEY_ALIAS": "alias-da-chave"
}
```

Depois execute:

```bash
bash android-native/build-apk.sh
```

O APK alinhado, assinado e verificado (`apksigner verify` + `aapt2 dump badging`) será gerado em `android-native/build/Orbita-IDE-<versão>.apk`.

---

## Testes

### Suíte Python (16 módulos `unittest`)
Cobre agente, subagentes, checkpoints, worktrees, provedores externos, Google OAuth/failover, `models.dev`, contagem de tokens, compactação, memória e operações de workspace:

```bash
python3 -m unittest discover -s bridge/tests -v
```

### Parser de Markdown (Android/Java)
```bash
javac -d /tmp/orbita-md-test \
  android-native/src/com/orbita/ide/OrbitChatMarkdown.java \
  android-native/tests/ChatMarkdownTest.java
java -cp /tmp/orbita-md-test com.orbita.ide.ChatMarkdownTest
```

---

## Estrutura do Repositório

```text
orbita-ide/
├── android-native/
│   ├── src/com/orbita/ide/     # UI nativa, bridge HTTP, terminal, Git, pickers
│   ├── res/                    # Animações, estilos, ícone vetorial, network_security
│   ├── tests/                  # Testes unitários Java (Markdown)
│   ├── tools/                  # Orquestrador de build/assinatura e zipalign em Python
│   ├── AndroidManifest.xml
│   └── build-apk.sh
└── bridge/
    ├── orbita_server.py        # Servidor HTTP/SSE loopback e roteador RPC
    ├── local_engine.py         # Scheduler local, subagentes, crons e stop replies
    ├── agent_runner.py         # Loop do agente, 40+ tools, aprovações e steer
    ├── agent_checkpoints.py    # Edições atômicas, diffs e rollback
    ├── workspace_ops.py        # Filesystem, PTY, builds, preview e auditoria
    ├── openai_compat_provider.py / external_providers.py
    ├── google_ide_provider.py  / google_accounts.py
    ├── models_dev.py           # Cache e busca do catálogo models.dev
    ├── token_usage.py          # Contabilidade de tokens, limites e compactação
    ├── orbita_memory.py        # Integração de memória por escopo
    ├── memory_core/            # Motor SQLite WAL + FTS5 + Embeddings 128d + MCP
    └── tests/                  # Suíte de testes automatizados
```

---

## Persistência Local

Todos os dados ficam em `~/.local/share/orbita-ide/state` (ou no caminho passado em `--state`):

| Arquivo / Pasta | Conteúdo |
| --- | --- |
| `orbita.sqlite3` | Projetos, sessões, jobs, eventos, mensagens, crons e uso de tokens |
| `workspace.sqlite` | Workspaces, revisões de arquivos, processos, builds e checkpoints |
| `google-accounts.sqlite3` | Contas Google OAuth, failover e seleção de raciocínio |
| `external_providers.json` | Provedores OpenAI-compatíveis, favoritos e overrides de contexto |
| `models_dev_cache.json` | Índice compactado local do catálogo `models.dev` (TTL 7 dias) |
| `orbita-memory/*.sqlite` | Bancos isolados de memória cognitiva (pessoal e por pasta de projeto) |
| `bridge.token` | Token Bearer de autenticação local (`0600`) |

---

## Licença

Distribuído sob a licença **GNU General Public License v3.0 (GPL-3.0)**. Veja o arquivo [LICENSE](LICENSE) para o texto completo.

Qualquer modificação ou distribuição derivada (incluindo builds/APKs modificados) deve manter o código-fonte aberto sob os mesmos termos da GPL-3.0.

---

## Nota sobre o Login Google (OAuth)

- O login com conta Google é um recurso **opcional/experimental** que utiliza uma credencial OAuth padrão decodificada em runtime pela ponte para facilitar o uso imediato.
- Por depender de endpoints externos que podem mudar ou exigir manutenção, o modo **recomendado e mais estável** para uso contínuo é **BYOK** (API Key própria via Google AI Studio, OpenRouter, DeepSeek, Groq ou qualquer provedor OpenAI-compatible pelo catálogo `models.dev`).
- Caso prefira usar suas próprias credenciais OAuth no fluxo Google, informe um arquivo JSON via `--google-oauth-client` (ou configure `ORBITA_GOOGLE_CLIENT_ID` e `ORBITA_GOOGLE_CLIENT_SECRET`).
