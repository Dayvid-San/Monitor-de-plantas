[← Voltar ao índice](README.md)

# Simulador: a horta sem comprar nada

O simulador roda no computador, com Docker, o **mesmo programa** que vai no ESP32 (dentro do emulador
QEMU), o **mesmo servidor** e o **mesmo painel**. Só a terra, a água, a luz e o roteador são de mentira.

## Ligar

Precisa do [Docker](https://docs.docker.com/engine/install/) com o Compose. Na primeira vez ele baixa
alguns gigabytes (o kit de compilação do ESP32) e demora bastante.

```bash
cd simulador
docker compose up --build
```

| Endereço | O que é |
|---|---|
| http://localhost:8090 | O "mundo": umidade, bomba e lâmpada de cada vaso, e botões para causar problemas |
| http://localhost:3000 | O painel da horta |
| http://localhost:8081 | O painel de emergência do ESP32 (só responde quando ele o abre) |

Dois vasos virtuais aparecem sozinhos no painel. As esperas são curtas para dar para assistir
(leitura a cada 10 s, pausa de 45 s entre regas).

## O que testar

| Situação | Como provocar | O que deve acontecer |
|---|---|---|
| Rega automática | "Secar a terra" | A bomba liga e a rega aparece no histórico da planta |
| Reservatório vazio | "Esvaziar o reservatório" | Depois de 3 regas sem efeito, a rega automática é suspensa |
| Anoiteceu | "Sempre noite" | A lâmpada acende em menos de 1 minuto |
| Servidor caiu | `docker compose stop backend` | A rega continua; em 3 minutos abre o painel em :8081 |
| Servidor voltou | `docker compose start backend` | O painel de emergência fecha e as regas feitas nesse tempo chegam ao histórico |
| Roteador caiu | "Desligar o roteador" | Igual a servidor caído, visto do ESP32 |
| Apagão no ESP32 | `docker compose restart esp32` | Ele volta com os ajustes guardados |

Para ver o que o ESP32 está escrevendo: `docker compose logs -f esp32`.
Para desligar: `docker compose down` (com `-v` apaga também os dados do simulador).

## O que o simulador não testa

Fiação, relés, bombas e sensores de verdade; calibração; o Wi-Fi do ESP32 (no emulador ele usa rede
cabeada, e a rede "Horta-XXXX" não aparece no celular); o sensor DHT22 de verdade; a câmera
(ESP32-CAM); e a rede de emergência do computador. Antes de confiar as plantas ao aparelho, teste com
um vaso só.
