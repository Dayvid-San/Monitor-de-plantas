# Contexto: Firmware do nó de sensores (`firmware/plant-node`)

Carregue este contexto para tarefas no firmware ESP-IDF (C puro) que lê sensores e controla as bombas de rega.

## Stack

ESP-IDF v5.x, C puro (sem Arduino/C++). Componentes usados: `esp_wifi`, `esp_netif`, `esp_event`, `nvs_flash`, `esp_http_client`, `json` (cJSON), `driver` (GPIO), `esp_adc` (ADC oneshot).

## Mapa de arquivos

- `main.c` — `app_main()`: conecta Wi-Fi, inicializa ADC e bombas, entra num loop com dois timers independentes controlados por `esp_timer_get_time()`.
- `wifi_connect.c/.h` — conexão Wi-Fi station (event group, reconexão sem limite) e o AP de emergência. Genérico, recebe SSID/senha por parâmetro.
- `soil_sensor.c/.h` — wrapper sobre `adc_oneshot`: um único `adc_oneshot_unit_handle_t` (ADC_UNIT_1) compartilhado, canais configurados sob demanda e cacheados (`s_channel_configured[]`). `sensor_read_raw()` devolve a média de 8 amostras e `sensor_raw_to_pct()` converte usando a calibração do canal (do dashboard ou, na falta, de `plant_config.h`).
- `dht22.c/.h` — driver bit-bang do DHT22 (sem componente externo). Usa `esp_timer_get_time()` para medir largura de pulso com timeout, e `portDISABLE_INTERRUPTS()`/`portENABLE_INTERRUPTS()` durante a janela crítica de leitura dos 40 bits. Retorna `ESP_ERR_TIMEOUT` ou `ESP_ERR_INVALID_CRC` em falha — o chamador trata isso como leitura ausente (`NAN`), não aborta o ciclo.
- `pump.c/.h` — configura os GPIOs de relé como saída e liga/desliga respeitando `PUMP_ACTIVE_LEVEL`.
- `lamp.c/.h` — o mesmo para o relé da lâmpada (`LAMP_ACTIVE_LEVEL`); `lamp_gpio = GPIO_NUM_NC` significa sem lâmpada.
- `backend_client.c/.h` — monta/envia JSON (cJSON) para `POST /api/ingest/sensors`, e faz `GET` + parse de `/commands` e `/config`. Usa um buffer estático (`s_response_buf`, 4KB) preenchido via `HTTP_EVENT_ON_DATA` no event handler — não é reentrante/thread-safe, assume uso de uma única task.
- `history.c/.h` — últimas 48 h na RAM (uma amostra a cada 10 min), com mutex. As não enviadas vão em lotes de 24 por ciclo para `/api/ingest/history`.
- `local_panel.c/.h` + `panel.html` — painel de emergência (`esp_http_server`): `/`, `/status`, `/history?channel=N`, `POST /action`. Roda em outra task e só anota pedidos; `run_emergency_panel()` em `main.c` abre, atende e fecha.
- `plant_config.example.h` — **copiar para `plant_config.h`** (gitignored) antes de compilar. Define `PLANT_CHANNELS[]` (um item por planta: canais ADC de umidade e luz, GPIOs da bomba e da lâmpada, limiares padrão, tempo máximo de bomba, calibração inicial), `PUMP_ACTIVE_LEVEL`, `LAMP_ACTIVE_LEVEL`, `DHT22_GPIO` e `PUMP_COOLDOWN_SEC`.
- `Kconfig.projbuild` — menu "Plant Node Configuration": SSID/senha Wi-Fi, `PLANT_DEVICE_ID`, host/porta do backend, intervalos de leitura e de poll de comandos.

## Loop principal (`main.c`)

Um único `while(1)` com tick de 1s, dois timers independentes (segundos, via `esp_timer_get_time()/1000000`):

- A cada `CONFIG_PLANT_COMMAND_POLL_INTERVAL_SEC` (padrão 8s): `handle_pending_commands()` — busca comandos `water_now` e chama `run_pump_cycle()` para o canal correspondente, ignorando o cooldown (é um pedido explícito do usuário). `refresh_config` busca a config na hora e aplica o modo manual das lâmpadas.
- A cada `CONFIG_PLANT_READ_INTERVAL_SEC` (padrão 60s): `refresh_effective_config()` (busca `moisture_min/max/auto_water` do backend, mantém os valores atuais se a chamada falhar) seguido de `read_and_report()` (lê DHT22 e, por canal, umidade e luz; decide rega e lâmpada; envia tudo).

### Estado em runtime (arrays indexados pela posição em `PLANT_CHANNELS[]`, não pelo número do canal)

- `s_effective[]` — ajustes efetivos do vaso (limiares, modos, horários), inicializados a partir de `plant_config.h` e sobrescritos pelo `refresh_effective_config()` quando o backend responde. **É assim que o toggle "Auto" e a edição de limiares do dashboard chegam ao dispositivo** — com atraso de até um ciclo de leitura.
- `s_last_water_us[]` — timestamp da última rega, usado para o cooldown (`PUMP_COOLDOWN_SEC`) na rega automática (não se aplica à rega manual).
- `s_watered_since_last_report[]` — flag para reportar `pump_active=true` na leitura enviada mesmo que a bomba já tenha sido desligada antes do envio (o ciclo de rega roda e termina dentro do mesmo ciclo síncrono, antes do POST).

### `run_pump_cycle()`

Liga o relé, e a cada 1s (até `pump_max_seconds`, trava de segurança) relê a umidade do canal e para cedo se atingir `moisture_max` — é o único lugar que efetivamente aciona uma bomba. Cada ciclo entra em `s_waterings[]` (até 32), que só é esvaziada quando o backend confirma o recebimento.

### `update_lamp()`

Em `LAMP_ON`/`LAMP_OFF` obedece ao dashboard (`LAMP_ON` por no máximo `LAMP_MANUAL_MAX_SEC`, 12 h, depois `lamp_return_mode`). Em `LAMP_SCHEDULE` fica acesa durante toda a janela. Em `LAMP_AUTO`, dentro da janela `light_start_min`–`light_end_min`, acende após 3 leituras seguidas abaixo de `light_min`. Como o LDR enxerga a própria lâmpada, a cada `LAMP_RECHECK_SEC` ela apaga por 1 s para medir só a luz natural e só fica apagada se houver `light_min` + 5%. O relógio vem do `now_local_min` de `/config`; sem nenhuma sincronização desde o boot, a lâmpada fica apagada.

### `water_on_schedule()`

Na rega programada, `due_slot()` acha o horário valendo agora (até `SCHEDULE_GRACE_MIN`, 2 h de atraso) que ainda não foi atendido. O último atendido fica na NVS e é gravado antes de regar. A rega é pulada se a terra já está em `moisture_max`.

## Resiliência (offline-first)

- `wifi_connect_start()` espera até ~30 s e devolve `ESP_ERR_TIMEOUT` sem abortar; `app_main` só loga e segue (a rega local não depende de rede). A reconexão em segundo plano não tem limite de tentativas.
- Watchdog de tarefa (`esp_task_wdt`, 30 s em `sdkconfig.defaults`) cobre o laço principal; `run_pump_cycle()` e o laço chamam `esp_task_wdt_reset()`. `sdkconfig` antigo não herda o default novo — apague-o.
- Trava de reservatório vazio: `s_failed_cycles[]` conta regas automáticas seguidas sem a umidade voltar a `moisture_min`; ao chegar em `PUMP_MAX_FAILED_CYCLES` (3, sobrescrevível em `plant_config.h`) a rega automática do canal pausa. Zera quando a umidade volta ao normal ou chega `water_now`.
- Ajustes na NVS (`save_config()`/`load_config()`): valem depois de um apagão até o backend responder.
- Rede de emergência: 3 min sem backend → `wifi_ap_start()` (APSTA) + painel. Com o AP no ar a reconexão automática para e `wifi_ap_retry_station()` tenta a cada 30 s (120 s com celular ligado), porque a varredura troca de canal.
- Com o backend fora, só o ciclo de leitura tenta falar com ele: evita empilhar timeouts de 5 s no laço.
- Chave de API: Kconfig `PLANT_API_KEY` vira o header `X-API-Key` nas três chamadas de `backend_client.c` (vazia = sem header).

## Contrato com o backend

Ver `doc_agents/backend.md` para o lado servidor. Resumo do que este firmware fala:
- `POST /api/ingest/sensors` a cada ciclo de leitura.
- `GET /api/devices/:device_id/commands` a cada poll de comando.
- `GET /api/devices/:device_id/config` a cada ciclo de leitura, antes de decidir a rega automática.

## Pegadinhas ao mexer aqui

- **`plant_config.h` não existe no repo** (só o `.example.h`) — sem copiar e ajustar, `idf.py build` falha por header ausente.
- Um `plant_config.h` de versão anterior não compila (campos novos por planta): copie o exemplo de novo e repasse os pinos.
- Sensores de umidade e os LDRs precisam estar em pinos **ADC1** (`GPIO32`–`GPIO39`) — ADC2 conflita com o driver Wi-Fi e não pode ser lido com Wi-Fi ativo.
- `PUMP_ACTIVE_LEVEL` depende do módulo relé físico (muitos módulos baratos são ativos em nível baixo) — inverter isso sem checar o hardware liga a bomba permanentemente em vez de desligada no boot.
- Vaso sem algum equipamento: `NO_SENSOR` no canal ADC ou `GPIO_NUM_NC` no relé. Só marcar "não tem" no dashboard também impede o uso, mas depois de reiniciar sem rede vale o `plant_config.h`.
- `PLANT_CHANNEL_COUNT` vem de `sizeof(PLANT_CHANNELS)/sizeof(PLANT_CHANNELS[0])` — adicionar uma planta é só adicionar uma entrada ao array, nada mais precisa mudar no código.
- O firmware **não valida** se o `channel` que ele envia tem uma planta cadastrada no backend — leituras de canais não cadastrados são aceitas pelo firmware e só descartadas do lado do backend (ver `doc_agents/backend.md`).
- `backend_client.c` não é thread-safe (buffer estático global) — se algum dia este firmware ganhar mais de uma task chamando funções de rede, isso precisa ser revisto.
