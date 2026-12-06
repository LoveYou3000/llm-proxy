# llm-proxy

管理多个大模型、对外提供统一访问入口的代理服务。

- 所有上游都是 **OpenAI Chat Completions 兼容接口**（OpenRouter、DeepSeek、通义、vLLM、Ollama 等），通过 YAML 配置。
- 同一个模型名配置在多个上游上时，自动 **加权轮询 + 故障转移**。
- 同时对外提供 **OpenAI 规范**（`/v1/chat/completions`）与 **Anthropic 规范**（`/v1/messages`）两套接口。收到 Anthropic 规范的请求时转成 OpenAI 格式发给上游，再把响应转回 Anthropic 格式，因此可以直接当作 Claude Code 等客户端的后端。
- 支持 **模型别名、配置热更新、会话粘性、熔断、Prometheus 指标**。
- 支持 **插件机制**：每个插件是一个独立的 jar 包，放入插件目录即可拦截、修改请求与响应（借鉴 CLIProxyAPI 的扩展方式），详见[插件机制](#插件机制)。

技术栈：Java 8、Spring Boot 2.7.18。除 JVM 外不依赖任何中间件，配置、路由规则、会话与熔断状态都保存在进程内存中。

本项目是 [CLIProxyAPI](https://github.com/router-for-me/CLIProxyAPI) 的精简 Java 版：去掉了从 Codex、Claude Code、Gemini CLI 等命令行工具反向代理的能力，只保留“OpenAI 兼容上游 + 双规范接口 + 负载均衡”这条主线。

## 快速开始

### 环境

- JDK 8 及以上（开发与测试均基于 `1.8.0_472`，更高版本未做验证）
- Maven 3.x（仅构建时需要）

### 构建与运行

```bash
mvn -B package                      # 运行全部测试并打包
java -jar llm-proxy-server/target/llm-proxy-server-0.1.0-SNAPSHOT.jar
```

默认监听 **8318** 端口。上游列表为空时服务照常启动，只是所有对话请求都会返回 404，需要先写一份配置：

```bash
mkdir -p config
cat > config/application.yaml <<'EOF'
llm-proxy:
  api-keys:
    - "sk-local-change-me"          # 客户端调用本代理使用的 Key
  providers:
    - name: "openrouter"
      base-url: "https://openrouter.ai/api/v1"
      api-key: "${OPENROUTER_API_KEY}"
      models:
        - name: "openai/gpt-4o"
          alias: "chat"               # 客户端用 "chat" 这个名字访问
    - name: "deepseek"
      base-url: "https://api.deepseek.com/v1"
      api-key: "${DEEPSEEK_API_KEY}"
      models:
        - name: "deepseek-chat"
          alias: "chat"               # 同一个名字出现在两个上游上 → 自动负载均衡
EOF

export OPENROUTER_API_KEY=... DEEPSEEK_API_KEY=...
java -jar llm-proxy-server/target/llm-proxy-server-0.1.0-SNAPSHOT.jar
```

验证：

```bash
curl -s http://127.0.0.1:8318/actuator/health
curl -s -H "Authorization: Bearer sk-local-change-me" http://127.0.0.1:8318/v1/models

curl -s http://127.0.0.1:8318/v1/chat/completions \
  -H "Authorization: Bearer sk-local-change-me" -H "Content-Type: application/json" \
  -d '{"model":"chat","messages":[{"role":"user","content":"你好"}]}'

# Anthropic 规范
curl -s http://127.0.0.1:8318/v1/messages \
  -H "x-api-key: sk-local-change-me" -H "anthropic-version: 2023-06-01" -H "Content-Type: application/json" \
  -d '{"model":"chat","max_tokens":1024,"messages":[{"role":"user","content":"你好"}]}'
```

### 在客户端里使用

```python
# OpenAI SDK
client = OpenAI(base_url="http://127.0.0.1:8318/v1", api_key="sk-local-change-me")

# Anthropic SDK
client = Anthropic(base_url="http://127.0.0.1:8318", api_key="sk-local-change-me")

# Claude Code
# ANTHROPIC_BASE_URL=http://127.0.0.1:8318 ANTHROPIC_AUTH_TOKEN=sk-local-change-me claude
```

## 配置

### 配置文件放在哪里

沿用 Spring Boot 的规则，jar 内的 `application.yaml` 只提供默认值，下面的来源依次覆盖它：

1. 工作目录下的 `./config/application.yaml`（推荐，支持热更新）
2. 工作目录下的 `./application.yaml`
3. 环境变量、命令行参数（如 `--llm-proxy.api-keys[0]=sk-xxx`、`--server.port=8080`）

环境变量里名字统一大写、`-` 去掉、`.` 换成 `_`，列表要用**逗号分隔**写在一个变量里，例如 `LLM_PROXY_API_KEYS="sk-a,sk-b"`。
注意 `LLM_PROXY_API_KEYS_0_` 这种带下标的写法**不会生效**，且不会报错——配置了鉴权却没生效会让代理变成不鉴权，启动后请留意日志里有没有
`未配置 llm-proxy.api-keys` 的警告。

也支持 `profile` 专属文件（`config/application-prod.yaml` 配合 `--spring.profiles.active=prod`）。
真实 Key 建议通过 `${ENV_NAME}` 占位符从环境变量读取，不要写进版本库。仓库的 `.gitignore` 已忽略 `config/local/`，可以用
`--spring.config.additional-location=file:./config/local/` 把私有配置放在那里。

### 完整示例

```yaml
llm-proxy:
  # 客户端调用本代理时使用的 API Key，支持 Authorization: Bearer <key> 与 x-api-key 两种传法。
  # 留空表示不鉴权（任何人都能直接调用），对外暴露时务必配置
  api-keys:
    - "sk-local-change-me"

  routing:
    # 单次请求最多尝试的上游个数（含第一个），0 表示不限制：每个候选上游至多尝试一次
    max-attempts: 0
    # 触发故障转移的 4xx 状态码。5xx、连接失败、超时一律会转移，无需在此列出。
    # 如需在上游 Key 失效(401/403)或模型不存在(404)时也切换到其它上游，把对应状态码加进来即可
    retry-on-status: [408, 429]

    circuit-breaker:
      # 上游连续失败达到该次数后进入冷却
      min-failures: 2
      # 冷却时长，冷却期内新请求优先选择其它上游，到期后自动恢复尝试
      cooldown: 30s

    session-affinity:
      # 同一会话尽量路由到同一上游，提高上游 prompt cache 命中率；该上游不可用时自动切换
      enabled: true
      # 会话与上游绑定关系的保留时长，每次命中后续期
      ttl: 1h

  # 响应里的 model 字段：upstream 保留上游返回的模型名；requested 改写为客户端请求的模型名
  response-model: upstream

  http:
    # 建立连接超时
    connect-timeout: 10s
    # 从连接池获取连接的等待超时
    connection-request-timeout: 10s
    # 读取上游数据的超时（流式响应指两个数据块之间的最大间隔）
    read-timeout: 300s
    # 连接池上限；每个进行中的流式请求会占用一个连接
    max-connections: 200
    max-connections-per-route: 100

  # 上游列表。所有上游都必须是 OpenAI Chat Completions 兼容接口
  providers:
    - name: "openrouter"
      base-url: "https://openrouter.ai/api/v1"
      api-key: "${OPENROUTER_API_KEY}"
      # 额外请求头，会原样附加到发往上游的请求上（可用来覆盖 Authorization、User-Agent 等）
      headers:
        HTTP-Referer: "https://example.com"
        X-Title: "llm-proxy"
      # 负载均衡权重，默认 1；设为 0 表示停用该上游
      weight: 3
      # 以下均为可选项，缺省继承全局设置
      # connect-timeout: 10s
      # read-timeout: 300s
      # 流式请求时向上游追加 stream_options.include_usage，以便统计 token 用量
      # stream-options-include-usage: true
      # Anthropic 请求的 assistant 消息里的 thinking 块是否回传为 reasoning_content。
      # DeepSeek、Kimi 等思考模型在工具调用多轮中要求回传，否则可能返回 400
      # replay-thinking: false
      # 该上游支持的 reasoning_effort 取值，默认只发 low / medium / high
      # supported-reasoning-efforts: [low, medium, high, xhigh]
      # Anthropic 的 max_tokens 写到哪个字段，OpenAI 的推理模型需要改为 max_completion_tokens
      # max-tokens-field: max_tokens
      models:
        # name 是上游真实的模型名；alias 是客户端使用的名字（可选，缺省客户端直接用 name 访问）
        - name: "openai/gpt-4o"
          alias: "chat"
        - name: "anthropic/claude-sonnet-4.5"
          alias: "claude-sonnet-4.5"
    - name: "deepseek"
      base-url: "https://api.deepseek.com/v1"
      api-key: "${DEEPSEEK_API_KEY}"
      models:
        - name: "deepseek-chat"
          alias: "chat"             # 与上面同名 → 两个上游之间按权重 3:1 分流
        - name: "deepseek-reasoner"
```

### 配置项说明

`llm-proxy` 下的全部配置项，以及各配置项对应的默认值：

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `api-keys` | 空 | 客户端 Key 列表。为空表示不鉴权 |
| `routing.max-attempts` | `0` | 单次请求最多尝试的上游个数，`0` 表示不限制 |
| `routing.retry-on-status` | `[408, 429]` | 触发故障转移的 4xx 状态码。5xx 与连接类错误不受此项控制，总会转移 |
| `routing.circuit-breaker.min-failures` | `2` | 上游连续失败多少次后进入冷却 |
| `routing.circuit-breaker.cooldown` | `30s` | 冷却时长 |
| `routing.session-affinity.enabled` | `true` | 是否启用会话粘性 |
| `routing.session-affinity.ttl` | `1h` | 会话绑定关系的保留时长 |
| `response-model` | `upstream` | 响应里的 `model` 字段用上游返回的名字还是客户端请求的名字 |
| `http.connect-timeout` | `10s` | 连接上游的超时，全局默认值 |
| `http.connection-request-timeout` | `10s` | 从连接池取连接的等待超时 |
| `http.read-timeout` | `300s` | 读取上游数据的超时，全局默认值 |
| `http.max-connections` | `200` | 连接池上限 |
| `http.max-connections-per-route` | `100` | 单个上游的连接数上限 |
| `providers` | 空 | 上游列表，见下表 |

每个上游（`providers[]`）的字段：

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `name` | 是 | 上游名称，必须唯一。会出现在日志、响应头和指标标签里 |
| `base-url` | 是 | 上游地址。代理会拼上 `/chat/completions`（已带则不再拼） |
| `api-key` | 否 | 上游 Key，以 `Authorization: Bearer <key>` 发送 |
| `headers` | 否 | 附加请求头，键值原样发送，可覆盖 `Authorization` 等 |
| `weight` | 否 | 负载均衡权重，默认 `1`；`0` 或负数表示停用该上游 |
| `connect-timeout` / `read-timeout` | 否 | 覆盖全局的同名超时 |
| `stream-options-include-usage` | 否 | `true` 时流式请求向上游追加 `stream_options.include_usage` |
| `replay-thinking` | 否 | `true` 时把 Anthropic 多轮里的 `thinking` 块作为 `reasoning_content` 回传给上游 |
| `supported-reasoning-efforts` | 否 | 该上游接受的 `reasoning_effort` 取值，默认 `[low, medium, high]` |
| `max-tokens-field` | 否 | Anthropic 的 `max_tokens` 写入的字段名，默认 `max_tokens` |
| `models` | 否 | 该上游提供的模型列表，见下 |

每个模型（`models[]`）的字段：

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `name` | 是 | 上游真实的模型名 |
| `alias` | 否 | 客户端使用的名字。不填时客户端直接用 `name` 访问；填了之后 `name` 和 `alias` 都可以访问 |

**别名是按上游注册的。** 客户端请求某个名字时，只在“这个名字出现在其 `name` 或 `alias` 里”的上游之间负载均衡。
如果希望别名 `chat` 在所有上游之间分流，就要在每个上游的模型上都写上这个别名。

### 配置热更新

从外部配置文件启动后（例如工作目录下有 `config/application.yaml`），代理每 2 秒检查一次这些文件所在目录里的
`*.yml` / `*.yaml` / `*.properties`，发现修改就重新加载，**不需要重启**。启动日志里会打印：

```
配置热更新已启用，正在监听: [/opt/llm-proxy/config]
```

重新加载复用 Spring Boot 自己的配置加载流程，所以 profile、`spring.config.import`、`${ENV}` 占位符的行为与启动时一致。

- **生效范围**：`llm-proxy` 下的全部配置（上游、模型、别名、Key、权重、超时、路由策略等）。端口、连接池大小、线程等其它配置修改后仍需重启。
- **平滑替换**：路由表整体替换，进行中的请求不受影响；熔断计数与会话绑定按上游名称保留。
- **出错不改**：新配置校验不通过（上游重名、缺少 `base-url`、YAML 语法错误等）或配置文件被删除、移走时，保留原配置并打印 `重新加载配置失败，继续使用之前的配置`，修好后会自动再次加载。
- **注意列表不会合并**：`providers` 是列表。如果用 profile 文件拆分配置，优先级高的文件里只要定义了 `providers`，就会整个替换低优先级文件里的列表。请在 profile 文件里写完整的 `providers`。

没有从外部配置文件启动时，热更新不启用（日志会提示），修改配置后需要重启。

## 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `POST` | `/v1/chat/completions` | OpenAI 规范对话接口，支持流式与非流式、工具调用、图片 |
| `POST` | `/v1/messages` | Anthropic 规范对话接口，支持流式与非流式、工具调用、图片与文档、thinking |
| `POST` | `/v1/messages/count_tokens` | 估算 Anthropic 请求的输入 token 数（见“已知限制”） |
| `GET` | `/v1/models` | 模型列表，按请求头返回 OpenAI 或 Anthropic 格式 |
| `GET` | `/v1/models/{id}` | 单个模型信息 |
| `GET` | `/actuator/health`、`/actuator/prometheus` | 健康检查与指标。**不经过客户端鉴权**，请勿直接暴露到公网 |

未实现：`/v1/responses`、embeddings、files、batches 等。

### 鉴权

配置了 `llm-proxy.api-keys` 后，`/v1/**` 下的请求必须携带其中一个 Key，两种传法都可以：

```
Authorization: Bearer <key>
x-api-key: <key>
```

Key 错误或缺失时返回 401，错误体的格式与请求使用的规范一致。`/v1/**` 已开放 CORS，浏览器页面可以直接调用。

### 模型列表的格式

`/v1/models` 同时被两种规范的客户端调用，按下面的规则决定返回哪种格式：

- 请求头带 `Anthropic-Version`，或 `User-Agent` 以 `claude-cli` 开头，或只带 `x-api-key` 而不带 `Authorization` → Anthropic 格式
- 其余情况 → OpenAI 格式

返回的是所有上游的 `name` 与 `alias` 的并集（已排序去重）。

## 路由与高可用

### 选路过程

1. 用客户端请求的模型名，找出所有提供它的上游（按配置顺序）。
2. 如果启用了会话粘性且该会话已绑定某个可用的上游，把它排在第一位；否则用**平滑加权轮询**选出第一个。
3. 处于熔断冷却中的上游被排到最后，只有其它上游都失败时才会轮到。
4. 按这个顺序逐个尝试，失败且可重试就换下一个，直到成功或达到 `routing.max-attempts`。

加权轮询对每个客户端可见的模型名各维护一份状态。权重相同时就是普通的轮流分配；权重不同时按比例打散，例如权重 `5:1:1` 得到 `A A B A C A A`。

### 故障转移

下面的情况会转移到下一个上游：

| 情况 | 是否转移 |
| --- | --- |
| 上游返回 5xx | 总是 |
| 上游返回 `routing.retry-on-status` 里的状态码（默认 408、429） | 总是 |
| 连接失败、连接超时、读取超时、取不到连接 | 总是 |
| 流式响应的第一个事件就是 `error` | 总是 |
| 流式响应没有任何内容就结束 | 还有其它候选上游时转移 |
| 其它 4xx（如 400、401、403、404） | 不转移，原样返回给客户端 |

**转移的边界是“响应还没有写给客户端”。** 非流式请求在完整拿到上游响应之前都不会写；流式请求会先攒着上游最开始的几个事件（角色名、空内容、心跳），
等第一个真正带内容的片段到来才提交响应，所以上面这些错误发生在这个时点之前时客户端完全察觉不到。

一旦开始写流式响应就无法再换上游：此时上游出错会在流里下发一个错误事件——OpenAI 规范是一条 `{"error":{...,"code":"upstream_stream_interrupted"}}` 加 `[DONE]`，Anthropic 规范是一个 `error` 事件。

全部候选上游都失败时，把**最后一个**上游的状态码和错误信息返回给客户端：OpenAI 客户端拿到的是上游原始的错误响应体，Anthropic 客户端拿到按状态码推导类型的 Anthropic 错误体；`Retry-After` 等响应头一并透传。

### 熔断

按**上游**计数（不区分模型）：可重试的失败连续达到 `min-failures` 次，该上游进入 `cooldown` 时长的冷却；期间它被排到候选列表最后，任一请求成功后计数清零。
所有上游都在冷却中时，照常按原顺序尝试。

### 会话粘性

同一会话的多次请求尽量发给同一个上游，以提高上游 prompt cache 的命中。会话标识按下面的顺序推导：

1. 请求头 `X-Session-Id`
2. Anthropic 请求里的 `metadata.user_id`
3. 首条 `user` 消息的内容哈希（同一会话的历史会被反复重发，首条消息保持不变）

绑定关系保存在内存里（最多 1 万条，LRU 淘汰），在 `ttl` 内每次命中都会续期。绑定的上游失败或不可用时自动切换，并改为绑定到新的上游。

注意第 3 条是启发式的：如果大量**互不相关**的请求都以同一句话开头（例如固定的开场提示），它们会被视为同一个会话而集中到一个上游。
这类场景请让客户端带上 `X-Session-Id`，或者把 `session-affinity.enabled` 设为 `false`。

## Anthropic 与 OpenAI 之间的转换

收到 Anthropic 规范的请求时，请求与响应都要经过转换；OpenAI 规范的请求则原样透传（只替换 `model`），响应体也逐字节透传。

### 请求：Anthropic → OpenAI

| Anthropic | OpenAI | 说明 |
| --- | --- | --- |
| `system` | 首条 `role: system` 消息 | 字符串或文本块数组都支持，多个块用空行拼接 |
| `messages` 里的文本块 | 消息的 `content` 字符串 | 同一条消息里的多个文本块合并 |
| `image` 块 | `image_url` 内容块 | `base64` 来源转成 data URL，`url` 来源直接使用 |
| `document` 块 | 文本，或 `file` 内容块 | 文本文档转成文本；base64 文档转成 `file`（带文件名）；无法转换的用占位文本提示模型 |
| `tool_use` 块 | `tool_calls` | 仅用于 `assistant` 消息 |
| `tool_result` 块 | `role: tool` 消息 | 结果里的图片等内容通过紧随其后的 `user` 消息转达 |
| `tools` | `tools[].function` | 没有 `input_schema` 的服务端工具会被跳过 |
| `tool_choice` | `tool_choice` | `auto`→`auto`，`any`→`required`，`none`→`none`，指定工具→`{"type":"function","function":{"name":...}}`；`allowed_tools` 会把 `tools` 收窄到允许的范围，再按 `mode` 取 `required` 或 `auto`；`disable_parallel_tool_use` → `parallel_tool_calls: false` |
| `max_tokens` | `max_tokens`（或上游配置的 `max-tokens-field`） | |
| `temperature`、`top_p`、`stop_sequences` | 同名字段 | |
| `thinking.budget_tokens` | `reasoning_effort` | 见下表 |
| `stream: true` | `stream: true` | 上游配置了 `stream-options-include-usage` 时追加 `stream_options.include_usage` |

`budget_tokens` 到 `reasoning_effort` 的对应关系（与 CLIProxyAPI 一致），再按上游的 `supported-reasoning-efforts` 取最接近的取值：

| `budget_tokens` | 等级 |
| --- | --- |
| `1` – `512` | `minimal` |
| `513` – `1024` | `low` |
| `1025` – `8192` | `medium` |
| `8193` – `24576` | `high` |
| `24577` – `32768` | `xhigh` |
| `32769` 及以上 | `max` |
| `-1` | `auto` |

另外，`thinking.type` 为 `adaptive` 时按 `xhigh` 处理，为 `disabled` 时不传 `reasoning_effort`。

默认上游只支持 `low` / `medium` / `high`，其余等级会折到最接近的一档（例如 `minimal`→`low`、`max`→`high`），`auto`、`none` 不传。
工具参数的 JSON Schema 会做轻度规范化，保证上游能接受：`type: object` 补上空的 `properties`，布尔形式的子 schema 转成对象，`\p{...}` 这类正则会被移除。

Anthropic 特有、OpenAI 无法表达的字段会被丢弃：`top_k`、`metadata`、`cache_control`、`container`、`mcp_servers`、各类 `betas` 等。

### 响应：OpenAI → Anthropic

| OpenAI | Anthropic |
| --- | --- |
| `finish_reason: stop` | `stop_reason: end_turn` |
| `finish_reason: length` | `stop_reason: max_tokens` |
| `finish_reason: tool_calls` | `stop_reason: tool_use` |
| `finish_reason: content_filter` | `stop_reason: refusal` |
| `reasoning_content`（或 `reasoning`、`reasoning_details`、`thinking`） | `thinking` 内容块 |
| `content` | `text` 内容块 |
| `tool_calls` | `tool_use` 内容块 |
| `usage.prompt_tokens` | `input_tokens`（扣除命中缓存的部分），缓存量写入 `cache_read_input_tokens` |

流式响应按 Anthropic 的事件序列输出：`message_start`、`ping`、`content_block_start/delta/stop`、`message_delta`、`message_stop`。
内容块严格按顺序开闭；工具调用的参数攒齐后在块结束前一次性下发，参数不是合法 JSON 时（通常是输出被截断）`stop_reason` 为 `max_tokens` 而不是 `tool_use`。

上游的流里夹带的心跳注释会转成 `ping` 事件。上游没有按流式返回而是给了一个完整对象时，代理会把它展开成一条完整的事件序列；
反过来，客户端要非流式而上游按流式返回时，代理会把流聚合成一个完整的对象。两种情况客户端都无感知。

## 插件机制

插件是一段独立打包的扩展逻辑（借鉴 [CLIProxyAPI](https://github.com/router-for-me/CLIProxyAPI) 的扩展方式），
可以在不修改代理代码的情况下拦截、修改请求与响应。每个插件是一个单独的 jar 包：

- **发现方式**：代理启动时扫描插件目录（默认 `./plugins`，可用 `llm-proxy.plugins.directory` 配置）下的所有 jar，
  通过标准的 Java SPI（`META-INF/services/com.zhang.llmproxy.plugin.api.LlmProxyPlugin`）发现实现类。
- **加载时机**：仅在启动时加载，jar 的增删改需要**重启生效**。单个 jar 损坏或插件初始化失败只影响它自己，不影响代理启动。
- **隔离方式**：每个 jar 一个独立的类加载器，parent-first 委派——插件可以使用宿主的所有类，插件之间互不可见。
  因此插件 jar **不要**打包宿主已有的依赖（jackson、servlet-api、slf4j 等），只编译依赖 `llm-proxy-plugin-api` 即可。

### 使用示例插件

仓库里的 `llm-proxy-example-plugin` 模块是一个完整的示例（请求/响应日志插件），构建后放进插件目录即可：

```bash
mvn -B package
mkdir -p plugins
cp llm-proxy-example-plugin/target/llm-proxy-example-plugin-0.1.0-SNAPSHOT.jar plugins/
java -jar llm-proxy-server/target/llm-proxy-server-0.1.0-SNAPSHOT.jar
# 启动日志会列出已加载的插件：已加载 1 个插件: request-logging(order=0, from=.../plugins/xxx.jar)
```

### 配置项

```yaml
llm-proxy:
  plugins:
    enabled: true          # 是否启用插件机制
    directory: plugins     # 插件 jar 所在目录（相对工作目录），不存在会自动创建
    disabled: []           # 按插件 name() 禁用
    config:                # 插件各自的配置，按 name() 分命名空间，插件经 PluginContext 读取
      request-logging:
        log-body: true
```

### 编写自己的插件

1. 新建一个 Maven 工程（Java 8 即可），只编译依赖插件 API（scope=provided，运行时由代理提供）：

```xml
<dependency>
    <groupId>com.zhang</groupId>
    <artifactId>llm-proxy-plugin-api</artifactId>
    <version>0.1.0-SNAPSHOT</version>
    <scope>provided</scope>
</dependency>
```

2. 实现 `com.zhang.llmproxy.plugin.api.LlmProxyPlugin`，按需覆写钩子（全部方法都有默认空实现）：

| 钩子 | 触发时机 | 能做什么 | 看到的数据格式 |
| --- | --- | --- | --- |
| `onRequest` | 解析出请求体、确定 model 之后，挑选上游之前 | 原地修改请求体（含 `model`，改了会改变路由）；抛 `PluginRejectionException` 拒绝请求 | **客户端使用的规范**（OpenAI 或 Anthropic） |
| `onUpstreamRequest` | 每次尝试访问上游之前（故障转移的每次尝试都会触发） | 增、删、改**发往上游的请求头**（大小写不敏感；可覆盖 Authorization） | 代理按上游配置构造好的头（Authorization、headers 配置项、Content-Type、Accept） |
| `onResponse` | 上游成功返回完整响应之后、写回客户端之前 | 原地修改响应 | 内部统一的 **OpenAI 规范**（`chat.completion`） |
| `onResponseChunk` | 流式响应的每个 chunk 事件（提交前攒下的事件也会经过） | 原地修改 chunk；返回 `false` 丢弃该 chunk | 内部统一的 **OpenAI 规范**（`chat.completion.chunk`） |
| `init` / `destroy` | 代理启动 / 关闭时各调用一次 | 初始化与清理资源 | — |

3. 在 `src/main/resources/META-INF/services/com.zhang.llmproxy.plugin.api.LlmProxyPlugin` 注册文件里写上实现类全名；
4. `mvn package` 打出插件 jar，放入插件目录，重启代理。

多个插件之间按 `order()` 升序执行（相同时按插件名排序），`order()` 默认为 0。
插件的容错原则：钩子里抛出的普通异常会被代理捕获并记录（fail-open，不影响转发），只有 `onRequest` 里抛出的
`PluginRejectionException` 会被当作“拒绝请求”回写错误响应。

完整的参考实现见 `llm-proxy-example-plugin/src/main/java/com/zhang/llmproxy/example/plugin/RequestLoggingPlugin.java`，
它演示了全部三个钩子、配置读取与请求级 attributes 暂存区的用法。

## 监控

### 指标

通过 `/actuator/prometheus` 暴露（`text/plain`）。指标名里的 `.` 在 Prometheus 中显示为 `_`，计数器带 `_total` 后缀。

| 指标 | 类型 | 标签 | 说明 |
| --- | --- | --- | --- |
| `llm.proxy.requests` | Counter | `api`, `model`, `provider`, `stream`, `outcome`, `status` | 客户端请求总数 |
| `llm.proxy.request.duration` | Timer（含直方图） | `api`, `model`, `provider`, `stream`, `outcome` | 客户端请求总耗时 |
| `llm.proxy.time.to.first.byte` | Timer（含直方图） | `api`, `model`, `provider` | 流式请求首个内容块的耗时 |
| `llm.proxy.upstream.attempts` | Counter | `provider`, `model`, `upstream_model`, `outcome`, `status`, `reason` | 对上游的尝试次数 |
| `llm.proxy.upstream.duration` | Timer | `provider`, `model`, `outcome`, `reason` | 单次上游尝试的耗时 |
| `llm.proxy.tokens` | Counter | `model`, `provider`, `type` | token 用量，`type` 为 `input` / `output` / `cached_read` / `cached_write` / `reasoning` |
| `llm.proxy.upstream.available` | Gauge | `provider` | 上游是否可用：`1` 可用，`0` 熔断冷却中 |
| `llm.proxy.upstream.in.flight` | Gauge | `provider` | 该上游上正在进行中的请求数 |
| `llm.proxy.sessions` | Gauge | 无 | 当前保存的会话绑定数量 |

- `api`：`openai` 或 `anthropic`。
- 请求指标的 `outcome`：`success`、`error`、`client_aborted`（客户端提前断开，此时 `status` 为 499）。
- 上游尝试指标的 `outcome`：`success`、`retryable_failure`（触发了故障转移）、`failure`。
- 上游尝试指标的 `reason`：`ok`、`http_error`、`stream_error`、`empty_stream`、`invalid_response`、`connect_timeout`、`pool_timeout`、`read_timeout`、`connection_error`。
- 请求的模型不在配置中时 `model` 标签记为 `unknown`，没有选到上游时 `provider` 记为 `-`。客户端的 Key 不会出现在任何标签里。

Prometheus 抓取配置示例：

```yaml
scrape_configs:
  - job_name: "llm-proxy"
    metrics_path: "/actuator/prometheus"
    static_configs:
      - targets: ["127.0.0.1:8318"]
```

### Grafana 看板

[`grafana/llm-proxy-overview.json`](grafana/llm-proxy-overview.json) 是一份现成的看板，导入即可使用：
在 Grafana 里选择 **Dashboards → New → Import**，上传该文件或粘贴内容，数据源选 Prometheus（Grafana 11 及以上）。

看板分六个分区，共 45 个面板，顶部的 **上游 / 模型 / 接口** 变量可以筛选全部面板：

| 分区 | 内容 |
| --- | --- |
| 概览 | 请求速率、错误率、P95 耗时、流式首字 P95、上游可用率、进行中的请求 |
| 请求 | 按接口 / 结果 / 状态码 / 模型的请求速率，各上游请求占比，流式与非流式占比 |
| 延迟 | 请求耗时分位、各接口 P95、流式首字时间分位、各上游尝试耗时与峰值 |
| 上游健康 | 上游可用性时间线与当前状态、故障转移速率、失败原因、非 2xx 状态码、成功率、尝试与失败次数 |
| Token 用量 | 按类型 / 上游 / 模型的 token 量，输入输出总量，缓存命中率，平均每次请求输出 token |
| 应用运行状态 | JVM 堆内存、CPU、线程、GC、HTTP 非 2xx 与耗时、WARN / ERROR 日志、运行时长等 |

标题带“时间范围内”的面板统计的是所选时间窗口的累计值。失败类面板在没有失败时显示为 0 或空，属正常现象。

### 日志

每个请求结束打一行访问日志（成功为 `INFO`，其余为 `WARN`）：

```
POST /v1/messages model=gpt-4o provider=deepseek stream=true status=200 1234ms attempts=1 tokens(in/out/cacheRead)=11/5/0
POST /v1/chat/completions model=gpt-4o provider=openrouter stream=false status=500 outcome=error 2100ms attempts=2 error=...
```

响应头 `X-LLM-Proxy-Provider` 标明该请求最终由哪个上游处理，便于排查。上游响应里对调试有价值的头（`x-request-id`、`request-id`、`retry-after`、`x-ratelimit-*`、`anthropic-ratelimit-*`）会透出给客户端。

## 已知限制

- **`count_tokens` 是估算值。** 上游是 OpenAI 兼容接口，没有对应的计数能力，代理按字符数估算：中日韩文字每个字 1 个 token，其余每 4 个字符 1 个 token，图片与文档按固定值计。只适合用来判断“是否接近上限”，不能当作精确值。
- **转换是有损的。** Anthropic 特有的字段（`cache_control`、`top_k`、`mcp_servers`、服务端工具等）无法在 OpenAI 规范里表达，会被丢弃；`thinking` 块默认也不回传给上游（可用 `replay-thinking` 打开）。
- **单实例。** 会话绑定、熔断状态、加权轮询状态都在进程内存中，多实例部署时各实例互不共享。流式请求全程占用一个 Servlet 线程，并发能力受 Tomcat 线程池（默认 200）限制。
- **管理端点没有鉴权。** `/actuator/**` 不校验客户端 Key，请通过网络隔离或反向代理限制访问。
- **插件只在启动时加载。** 插件目录下 jar 的增删改需要重启生效，没有热加载。
- **没有实现的功能**：`/v1/responses`、embeddings、用量统计与管理接口、请求调试日志、上游代理（`proxy-url`）、从 Codex / Claude Code 等命令行工具反向代理。

## 项目结构

Maven 多模块工程：

```
llm-proxy-parent/
├── llm-proxy-plugin-api/    插件 API：LlmProxyPlugin 接口、ProxyExchange、PluginContext 等，插件 jar 只编译依赖它
├── llm-proxy-server/        代理服务本体（fat jar），含插件加载与钩子分发
└── llm-proxy-example-plugin/  示例插件（请求/响应日志），可直接投入运行
```

`llm-proxy-server` 的源码结构：

```
src/main/java/com/zhang/llmproxy
├── common/      错误体、客户端规范识别、JSON 响应工具
├── config/      配置项绑定、CORS、配置热更新
├── controller/  接口、客户端鉴权、全局异常处理
├── metrics/     Prometheus 指标
├── plugin/      插件机制：目录扫描、类加载器、钩子分发
├── router/      路由表、加权轮询、熔断、会话粘性、配置校验
├── service/     请求转发主流程
├── translate/   Anthropic ⇄ OpenAI 请求与响应转换、token 估算
├── upstream/    上游 HTTP 客户端、SSE 解析
└── util/        JSON 工具
```

测试：`mvn -B test`。单元测试覆盖路由、转换、SSE 解析、热更新与插件加载分发；`ProxyIntegrationTest` 与
`ProxyServicePluginIntegrationTest` 启动完整的 HTTP 服务和模拟上游做端到端验证。
