[← Voltar ao índice](README.md)

# Usar a horta de fora de casa, pelo app da família

O servidor da horta continua na sua casa. O app da família ganha um **módulo da horta** na API que ele já tem:

```
app da família (Flutter / React) → API do app, módulo da horta ⇠ servidor da horta, em casa
        login de sempre                não guarda dados             abre a conexão
```

- Não é preciso abrir portas no roteador: é o servidor de casa que se conecta à API do app.
- A família usa o login de sempre. A chave da horta fica só nos dois servidores, nunca no celular.
- Sem internet em casa, o app avisa que a horta está desconectada e **não guarda pedidos para depois**. Dentro de casa, use o [painel pela rede local](sem-energia-ou-internet.md).
- De fora dá para ver plantas, histórico, regas, avisos e fotos, regar e mudar ajustes. Não dá para cadastrar nem apagar vasos.

> O módulo na API do app ainda não existe. A parte do servidor de casa já está pronta e fica desligada até ser configurada.

## Configuração, quando o módulo existir

1. Crie uma chave com `openssl rand -hex 32` e coloque-a na configuração da API do app.
2. No computador de casa, em `/etc/plant-monitor.env`:

   ```
   FAMILY_APP_URL=https://endereco-da-api-do-app/horta
   FAMILY_APP_KEY=a mesma chave
   ```

3. Rode `sudo systemctl restart plant-monitor`. O log mostra `[app-familia] conectado`.

## Para quem programa o módulo

**Conexão.** O servidor de casa abre um WebSocket em `<FAMILY_APP_URL>/agent` com o cabeçalho
`Authorization: Bearer <chave>`. O módulo deve:

- comparar a chave em tempo constante e fechar com o código `4401` se estiver errada; essa rota fica fora do login do app;
- manter uma conexão só: se chegar outra, vale a nova;
- mandar um ping do WebSocket a cada 20 s (o servidor de casa reconecta se ficar 70 s sem ouvir nada);
- aceitar mensagens de texto de até 8 MB, por causa das fotos;
- rodar numa instância só, ou encaminhar os pedidos à instância que tem a conexão.

**Mensagens.** Texto JSON. A resposta traz o mesmo `id` e pode chegar fora de ordem:

```
API → casa   {"id": "uuid", "method": "PATCH", "path": "/api/plants/3", "body": "{\"lamp_mode\":\"on\"}"}
casa → API   {"id": "uuid", "status": 200, "content_type": "application/json", "body_base64": "..."}
```

**O que pode ser pedido.** Qualquer outra rota recebe `403`:

| `method` e `path` | O que faz |
|---|---|
| `GET /api/plants` | vasos com ajustes, equipamentos e a última leitura |
| `PATCH /api/plants/{id}` | muda ajustes, por exemplo `{"lamp_mode": "on"}` (`on`, `off`, `auto`, `schedule`) |
| `POST /api/plants/{id}/water-now` | rega agora; `202` = pedido aceito, `409` = vaso sem bomba |
| `GET /api/plants/{id}/history?hours=24` | leituras |
| `GET /api/plants/{id}/waterings` | regas, com umidade antes e depois |
| `GET /api/plants/{id}/events` | avisos |
| `GET /photos/{arquivo}.jpg` | foto |

**Para o Flutter e o React**, o módulo expõe rotas próprias atrás do login e decide quem pode só ver e quem pode regar. Sugestão de erros:

- `503` se a casa não está conectada. Recuse na hora, sem fila, para ninguém regar horas depois sem querer.
- `504` se a resposta não chegar em 15 s ou a conexão cair no meio. O pedido **pode** ter sido executado, então o app não deve repetir uma rega sozinho.

Não há atualização ao vivo por aqui: o app busca de novo a cada 30 a 60 segundos com a tela aberta.
