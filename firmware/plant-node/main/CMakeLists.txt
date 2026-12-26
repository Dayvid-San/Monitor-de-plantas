idf_component_register(
  SRCS "main.c" "wifi_connect.c" "dht22.c" "soil_sensor.c" "pump.c" "lamp.c" "backend_client.c" "history.c" "local_panel.c"
  INCLUDE_DIRS "."
  EMBED_TXTFILES "panel.html"
  REQUIRES esp_timer esp_wifi esp_netif esp_event nvs_flash esp_http_client esp_http_server json driver esp_adc
)
