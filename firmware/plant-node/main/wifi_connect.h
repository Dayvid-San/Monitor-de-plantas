#pragma once
#include <stdbool.h>
#include "esp_err.h"

// Inicializa NVS + netif + wifi station e bloqueia até conectar, por no máximo
// ~30 s. Retorna ESP_OK se conectou, ou ESP_ERR_TIMEOUT se ainda sem rede — nesse
// caso a reconexão continua em segundo plano, sem limite de tentativas, e o
// chamador deve seguir operando offline em vez de abortar.
esp_err_t wifi_connect_start(const char *ssid, const char *password);

bool wifi_is_connected(void);

// Rede própria de emergência ("Horta-XXXX", WPA2), junto com o modo station.
// Enquanto ela está no ar a reconexão automática para, porque procurar o roteador troca de canal e
// derruba os celulares ligados aqui: chame wifi_ap_retry_station() de tempos em tempos.
esp_err_t wifi_ap_start(const char *password);
void wifi_ap_stop(void);
void wifi_ap_retry_station(void);
bool wifi_ap_has_clients(void);
