# Contexto: Backend (`backend/`)

Carregue este contexto para tarefas em `backend/` — API HTTP, banco de dados, análise de fotos, notificações, agendamento.

## Stack

Java 17 + Maven, servidor web **Javalin 6** (embutido sobre Jetty), `sqlite-jdbc` (síncrono, WAL), WebSocket nativo do Javalin (não Socket.IO), `nl.martijndwars:web-push` + BouncyCastle para Web Push/VAPID, Jackson para JSON. Sem ORM, sem framework de testes configurado, sem linter configurado. Empacotado como um único "fat jar" via `maven-shade-plugin` (`target/plant-monitor-backend.jar`).

> Este backend já foi reescrito uma vez: era Node.js/Express, migrado para Java a pedido do usuário. `doc/` e outros arquivos de `doc_agents/` já refletem a versão Java; não espere encontrar `package.json`/`node_modules` aqui.

## Mapa de arquivos

- `pom.xml` — dependências e o plugin de shade (fat jar).
- `src/main/resources/schema.sql` — única fonte de verdade do esquema (aplicado no boot). Ver seção Modelo de dados.
- `src/main/java/com/plantmonitor/Main.java` — ponto de entrada; despacha por `args[0]` (`start` é o padrão): `App.start()`, `Simulator.run()` ou `GenerateVapidKeys.run()`.
- `App.java` — monta o Javalin: config (CORS liberado, tamanho máx. de requisição, arquivos estáticos de `../frontend` e `data/photos`), registra os controllers, o endpoint WebSocket (`/ws`), os exception handlers centrais, e sobe o agendador.
- `db/Database.java` — conexão JDBC única e síncrona; helpers `queryAll`/`queryOne`/`update` (equivalentes a `.all()/.get()/.run()` do better-sqlite3 da versão antiga). `DbException` expõe `sqliteErrorCode` (hoje só distingue `SQLITE_CONSTRAINT_UNIQUE` do resto) para as rotas tratarem erros de negócio conhecidos.
- `util/JsonUtil.java` — conversões seguras de `Object` vindo de JSON (`asInt`/`asDouble`/`asLong`/`asBool`), `nowIso()` (timestamp UTC em milissegundos terminando em `Z`) e `randomHex()`.
- `ws/SocketHub.java` — substitui o `io.emit(...)` do Socket.IO: mantém os `WsContext` conectados e manda `{"type": "...", "payload": {...}}` para todos.
- `routes/IngestController.java` — escrita vinda dos dispositivos: `POST /api/ingest/sensors`, `POST /api/ingest/history` (leituras guardadas durante uma queda; um lote reenviado não duplica), `POST /api/ingest/photo`.
- `routes/CommandsController.java` — leitura pelos dispositivos (`GET /api/devices/:deviceId/commands`, `GET /api/devices/:deviceId/config`) e o gatilho de rega manual usado pelo dashboard (`POST /api/plants/:id/water-now`).
- `routes/PlantsController.java` — CRUD de plantas para o dashboard + `/history` + `/events`.
- `routes/PushController.java` — chave pública VAPID + inscrição de push.
- `service/ImageAnalysisService.java` — heurística de cor (ver seção própria).
- `service/NotificationService.java` — envio de Web Push; `init(publicKey, privateKey)` é chamado por `App` a partir de `data/vapid.json` — se o arquivo não existir, fica sem inicializar e `notifyAll()` vira no-op silencioso.
- `service/SchedulerService.java` — `ScheduledExecutorService` a cada 5 min, marca dispositivos sem enviar dados há mais de 30 min (`devices.offline_notified`) e dispara evento/push uma única vez por período offline.
- `GenerateVapidKeys.java` — gera `data/vapid.json` uma vez (não sobrescreve se já existir); usa `KeyPairGenerator("EC", "BC")` + `nl.martijndwars.webpush.Utils.encode(...)` para o formato de chave que `PushService` espera.
- `Simulator.java` — fake ESP32 completo (leituras + resposta a comandos) usando `java.net.http.HttpClient`, útil para testar sem hardware. Ver `java -jar ... simulate` no `CLAUDE.md` raiz.
- `data/` — tudo gitignored e gerado em runtime: `plants.db`, `photos/*.jpg`, `vapid.json`.

## Segurança, retenção e testes

- `service/FamilyAppLink` — conexão de saída com a API do app da família (só com `FAMILY_APP_URL`). `ALLOWED` lista tudo o que pode ser pedido de fora. Ver `doc/acesso-de-fora.md`.
- `util/ApiKeyGuard` — se `DEVICE_API_KEY` estiver definida, exige `X-API-Key` em `/api/ingest/*` e `/api/devices/*` (401 com `ctx.skipRemainingHandlers()`; não lançar `UnauthorizedResponse`, o handler `Exception.class` de `App` o transformaria em 500). Rotas do dashboard ficam abertas de propósito.
- `service/RetentionService` — limpeza diária (leituras 90 d, fotos 30 d + arquivo, eventos 180 d, comandos consumidos 7 d); env `*_RETENTION_DAYS`, `0` desliga. O caminho do arquivo da foto passa por `new File(..).getName()` para nunca sair de `PHOTOS_DIR`.
- `App.create(apiKey, corsOrigins)` monta o servidor sem iniciar jobs; `App.start()` lê o ambiente, agenda `SchedulerService`/`RetentionService` e sobe. CORS só existe se `CORS_ORIGINS` estiver definida.
- `Database.init(dataDir)` aceita outro diretório (env `DATA_DIR`, e os testes usam um temporário); `Database.close()` existe para os testes.
- Testes: `src/test/java` — `TestServer` sobe o app real em porta aleatória. Rode com `mvn test`.

## Convenções

- Todo acesso a banco passa por `Database.queryAll/queryOne/update` — não introduza um ORM nem um pool de conexões; é um projeto doméstico, uma única `Connection` compartilhada é suficiente (SQLite é single-writer de qualquer forma).
- Para transmitir eventos ao dashboard dentro de uma rota, use `SocketHub.broadcast(type, payload)` — nunca monte a mensagem WebSocket manualmente em outro lugar.
- Timestamps gravados via `datetime('now')` no schema ficam em UTC, formato `"YYYY-MM-DD HH:MM:SS"` (sem `T`/`Z`). Quando um payload de WebSocket é montado manualmente (ex. em `IngestController`), use `JsonUtil.nowIso()` — o frontend trata os dois formatos (ver `doc_agents/frontend.md`, gotcha de timestamp).
- Erros esperados de negócio (ex. constraint `UNIQUE` violada) devem ser capturados na própria rota e responder um status/mensagem específicos (ver `POST /api/plants` abaixo) — os `app.exception(...)` registrados em `App.java` são o *fallback* para o que não foi previsto (JSON malformado → 400, qualquer outra exceção → 500), não o lugar para tratar casos conhecidos.
- `Map.of(...)` do Java **lança `NullPointerException` se algum valor for `null`** (ex. `plant_id` opcional) — use `HashMap` nesses casos, como já feito em `IngestController`.

## Contratos das rotas

### `POST /api/ingest/sensors`
Body: `{ device_id, temp_c, humidity_pct, light_pct, plants: [{ channel, moisture_pct, pump_active, soil_raw, light_pct, light_raw, lamp_on, water_lockout }], waterings: [{ uid, channel, reason, duration_s, moisture_before, moisture_after, age_s }] }`. O `light_pct` da planta tem prioridade sobre o do dispositivo; os campos novos são opcionais (firmware antigo não manda). `waterings` vai para a tabela de mesmo nome, deduplicado por `(plant_id, uid)` (os três campos de ambiente e `moisture_pct` aceitam `null`). Para cada item de `plants`, busca a planta por `(device_id, channel)`; **se não achar, ignora silenciosamente** esse item (não é erro — permite que o dispositivo rode com canais ainda não cadastrados no dashboard). Grava em `readings`, transmite `reading:new`, e, quando `water_lockout` passa de falso para verdadeiro, grava evento `pump_ineffective` + push (`updateLockout()`; quem detecta que a rega não surte efeito é o ESP32).

### `POST /api/ingest/photo`
Multipart (limite 5MB checado manualmente via `UploadedFile.size()` — acima disso responde `400` direto, sem depender de exceção do Jetty). Campos: `camera_id` (obrigatório, aceito via form field ou query param), `plant_id` (opcional, **não validado contra a tabela `plants`** — confia no valor configurado no firmware). Arquivo no campo `photo`. Salva em `data/photos/<camera_id>-<timestamp>-<random>.jpg`, roda `ImageAnalysisService.analyzePhoto()` — se a imagem for inválida/corrompida (`ImageIO.read` retorna `null`), o arquivo salvo é apagado e a rota responde `400` em vez de deixar a exceção subir. Se a análise for bem-sucedida, grava em `photos`, transmite `photo:new`, e se `health_label` for `"critico"` grava evento `health_critical` + push.

### `GET /api/devices/:deviceId/commands`
Retorna comandos pendentes (`action`, `channel`) para aquele `device_id` e **marca todos como consumidos nessa mesma chamada** — não há confirmação de execução vindo do dispositivo, é fire-and-forget.

### `GET /api/devices/:deviceId/config`
Retorna, por canal, `moisture_min`/`moisture_max`, `has_soil_sensor`/`has_light_sensor`, `water_mode` (e `auto_water`, para firmware antigo), a programação (`water_time_min`, `water_time2_min`, `water_every_days`, `water_seconds`, `water_since`, `water_start_day`), `light_min`/`light_start_min`/`light_end_min`, `lamp_mode` (`auto`/`schedule`/`on`/`off`; `on` volta para `lamp_return_mode` após 12 h em `expireManualLamps()`), a calibração (`soil_raw_*`, `light_raw_*`, omitida se não feita) e `now_local_min` (hora local do servidor, que é o relógio das lâmpadas e da rega programada), a partir da tabela `plants` — é assim que o toggle "Auto" e a edição de limiares do dashboard chegam ao ESP32 (ver `doc_agents/firmware-plant-node.md`).

Todo `PATCH` de planta enfileira o comando `refresh_config` (no máximo um pendente por dispositivo) para o ESP32 buscar a config no próximo poll.

### `POST /api/plants/:id/water-now`
Responde `409` se o vaso não tem bomba. Só enfileira uma linha em `commands`; não fala com o dispositivo diretamente (não há conexão persistente com o ESP32).

### `GET /api/equipment`
Equipamentos já vistos e ainda sem planta: `channels` (canais de sensor que enviaram leitura mas não têm planta, com a última leitura; vêm de `detected_channels`, preenchida em `IngestController` no lugar do antigo "ignora silenciosamente") e `cameras` (câmeras que enviaram foto e nenhuma planta usa em `plants.camera_id`). Cadastrar a planta com o mesmo `(device_id, channel)`/`camera_id` tira o item da lista. Foto sem `plant_id` no firmware vai para a planta cuja `camera_id` é a da câmera. `plants.camera_id` entra por `ALTER TABLE` tolerante em `Database.applySchema` (o esquema não migra sozinho).

### `PlantsController`
CRUD padrão + `GET /:id/history?hours=N` (default 48, **limitado a `MAX_HISTORY_HOURS` = 720 horas/30 dias** — valores maiores, negativos ou não numéricos são normalizados em vez de dar erro) + `GET /:id/events` (últimos 50) + `GET /:id/waterings` (últimas 50; `moisture_later` é a primeira leitura entre 10 e 60 min depois) + `POST /:id/calibrate` (`{point: dry|wet|dark|bright}` grava a última leitura bruta, de no máximo 3 min, como extremo do sensor; `409` sem leitura recente ou se os dois pontos forem quase iguais). Faixas inválidas (mín. ≥ máx., janela de luz invertida) respondem `400`. `POST /` com `(device_id, channel)` já existente responde `409` com mensagem clara (captura `Database.DbException` com `sqliteErrorCode == "SQLITE_CONSTRAINT_UNIQUE"`) em vez de deixar o erro cru subir. `DELETE /:id` — como `readings`/`events` têm `ON DELETE CASCADE` e `photos.plant_id` tem `ON DELETE SET NULL`, apagar uma planta apaga seu histórico de leituras/eventos mas **as fotos permanecem no disco e no banco**, só perdem o vínculo.

## Modelo de dados (`src/main/resources/schema.sql`)

- `plants` — cada linha é um vaso, com seus equipamentos (`has_*`) e ajustes; os padrões e a validação ficam em `PlantsController.DEFAULTS`/`validate()`. Identidade real é `(device_id, channel)` (UNIQUE constraint), não o nome.
- `readings` — série temporal por `plant_id`.
- `waterings` — uma linha por ciclo de bomba; segue a retenção de `events`.
- Coluna nova em tabela existente: além do `schema.sql`, incluir em `Database.ADDED_COLUMNS`, que faz o `ALTER TABLE` nos bancos já criados.
- `photos` — por `camera_id`, com `plant_id` opcional.
- `events` — log usado tanto para exibir no dashboard quanto como histórico de quando um push foi disparado.
- `commands` — fila de comandos pendentes por `(device_id, channel)`, consumidos uma vez.
- `push_subscriptions` — assinaturas Web Push; entradas cujo envio retorna 404/410 são removidas automaticamente em `NotificationService`.
- `devices` — só rastreia `last_seen`/`offline_notified` para o alerta de dispositivo offline.

## Testar sem hardware

```bash
mvn package
java -jar target/plant-monitor-backend.jar            # terminal 1
java -jar target/plant-monitor-backend.jar simulate    # terminal 2 — cria 2 plantas de teste e gera tráfego
```
