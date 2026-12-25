[← Voltar ao índice](README.md)

# Usar a horta de fora de casa, pelo app da família

O servidor da horta continua na sua casa. Na internet fica só uma **porta de entrada** (a pasta `gateway/`),
que pode rodar no Railway:

```
app da família (Flutter / React) → API do app (Java) → porta de entrada (Railway) ⇠ servidor em casa
        login de sempre               guarda a chave       não guarda dados          abre a conexão
```

- Não é preciso abrir portas no roteador: é o servidor de casa que se conecta à porta de entrada.
- A família entra no app com o login de sempre. A chave da horta fica só na API do app, nunca no celular.
- Sem internet em casa, a porta de entrada responde que a horta está desconectada e **não guarda pedidos para depois**.
- De fora dá para ver plantas, histórico, regas, avisos e fotos, regar e mudar ajustes. Não dá para cadastrar nem apagar vasos.

## Configuração

1. Crie duas chaves diferentes, rodando `openssl rand -hex 32` duas vezes.
2. No Railway, crie um serviço a partir deste repositório com **Root Directory** `/gateway` e um domínio público, e defina:
   - `APP_KEY`: a chave que a API do app da família vai usar;
   - `HOME_KEY`: a chave que o servidor de casa vai usar.

   Use uma única réplica e deixe desligada a opção de dormir sem uso.
3. No computador de casa, em `/etc/plant-monitor.env`:

   ```
   GATEWAY_URL=https://o-endereco-gerado.up.railway.app
   GATEWAY_KEY=a mesma HOME_KEY
   ```

   Depois, `sudo systemctl restart plant-monitor`. O log mostra `[gateway] conectado`.

## Para quem programa o app da família

Todas as rotas `/v1` exigem o cabeçalho `Authorization: Bearer <APP_KEY>`.

| Rota | O que faz |
|---|---|
| `GET /v1/status` | `{"online": true, "last_seen": "..."}`: a horta está conectada? |
| `GET /v1/plants` | vasos com ajustes, equipamentos e a última leitura |
| `PATCH /v1/plants/{id}` | muda ajustes, por exemplo `{"lamp_mode": "on"}` (`on`, `off`, `auto`, `schedule`) |
| `POST /v1/plants/{id}/water-now` | rega agora; `202` = pedido aceito, `409` = vaso sem bomba |
| `GET /v1/plants/{id}/history?hours=24` | leituras |
| `GET /v1/plants/{id}/waterings` | regas, com umidade antes e depois |
| `GET /v1/plants/{id}/events` | avisos |
| `GET /v1/photos/{arquivo}` | foto JPEG |

Erros próprios da porta de entrada: `401` chave errada, `503` horta desconectada, `504` a horta não respondeu
(o pedido **pode** ter sido executado: confira antes de repetir uma rega). Mensagens em `{"error": "..."}`.

Na API em Java, exponha rotas próprias com o login do app e repasse:

```java
public class HortaClient {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String url = System.getenv("HORTA_URL"); // https://...up.railway.app
    private final String key = System.getenv("HORTA_KEY"); // APP_KEY

    public HttpResponse<String> plants() throws IOException, InterruptedException {
        return call("GET", "/v1/plants", null);
    }

    public HttpResponse<String> waterNow(long plantId) throws IOException, InterruptedException {
        return call("POST", "/v1/plants/" + plantId + "/water-now", null);
    }

    public HttpResponse<String> setLamp(long plantId, String mode) throws IOException, InterruptedException {
        return call("PATCH", "/v1/plants/" + plantId, "{\"lamp_mode\":\"" + mode + "\"}"); // valide mode antes
    }

    private HttpResponse<String> call(String method, String path, String json) throws IOException, InterruptedException {
        var body = json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json);
        return http.send(HttpRequest.newBuilder(URI.create(url + path))
            .timeout(Duration.ofSeconds(20)) // mais que os 15 s da porta de entrada
            .header("Authorization", "Bearer " + key)
            .header("Content-Type", "application/json")
            .method(method, body).build(), HttpResponse.BodyHandlers.ofString());
    }
}
```

O Flutter e o React chamam só a API do app. Não há atualização ao vivo por aqui: busque de novo a cada 30 a 60 segundos com a tela aberta.
