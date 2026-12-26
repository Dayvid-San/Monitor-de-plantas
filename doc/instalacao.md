[← Voltar ao índice](README.md)

# Instalação

Esta página assume que você já tem os componentes da [lista de compras](lista-de-compras.md)
(ou quer testar antes de comprar qualquer coisa — dá para fazer isso também,
veja a seção final). As etapas 2 e 3 envolvem usar um terminal e gravar
firmware nos ESP32 — se você não tiver familiaridade com isso, vale pedir
ajuda a alguém com experiência em programação para essa parte específica.

## 1. O "cérebro" do sistema (backend)

Isso roda num computador ou Raspberry Pi que fica sempre ligado em casa.
Requer **Java 17+** e **Maven** instalados nesse computador.

```bash
cd backend
mvn package
java -jar target/plant-monitor-backend.jar generate-vapid   # só na primeira vez — habilita as notificações
java -jar target/plant-monitor-backend.jar
```

O painel fica disponível em `http://localhost:3000` nesse computador. Para
abrir do celular, descubra o IP local do computador na sua rede (no Windows,
`ipconfig`; no Linux/Mac, `ip addr` ou `ifconfig`) e acesse, pelo navegador do
celular — **na mesma rede Wi-Fi** —, algo como `http://192.168.1.100:3000`.

## 2. Firmware do ESP32 de sensores

Isso é o programa que roda dentro do ESP32 pequeno preso perto das plantas.
Requer a ferramenta [ESP-IDF](https://docs.espressif.com/projects/esp-idf/en/stable/esp32/get-started/)
instalada no computador usado para gravar (não precisa ser o mesmo que roda o backend).

```bash
cd firmware/plant-node
cp main/plant_config.example.h main/plant_config.h   # depois, ajuste os pinos usados
idf.py set-target esp32
idf.py menuconfig   # configure aqui: Wi-Fi de casa, um nome para o dispositivo, e o IP do backend
idf.py -p /dev/ttyUSB0 flash monitor
```

O nome do dispositivo definido no `menuconfig` (`device_id`) vai precisar
bater exatamente com o que você cadastrar depois no dashboard — veja a etapa 4.

## 3. Firmware da câmera (opcional)

Só necessário se você comprou o módulo ESP32-CAM.

```bash
cd firmware/plant-cam
idf.py set-target esp32
idf.py menuconfig   # configure: Wi-Fi, um nome para a câmera, IP do backend, intervalo entre fotos (e a chave de API, se usar — etapa 8)
idf.py -p /dev/ttyUSB0 flash monitor
```

Lembre-se: durante a gravação, o pino IO0 do ESP32-CAM precisa estar ligado
ao GND (veja [lista de compras](lista-de-compras.md)); solte-o depois, para o
funcionamento normal.

## 4. Cadastrando as plantas no dashboard

1. Abra o dashboard no navegador e clique em **"+ Novo vaso"**.
2. Preencha o nome, a espécie (opcional), o **nome do dispositivo** (o mesmo
   `device_id` definido no passo 2) e o **número do canal** dessa planta
   (0 para a primeira planta ligada ao ESP32, 1 para a segunda, etc.).
3. Ajuste os limiares de umidade se quiser — o padrão já funciona bem para a
   maioria das plantas comuns de interior.
4. Repita para cada planta.

A partir daí, os dados aparecem no dashboard assim que o ESP32 mandar a
primeira leitura (por padrão, a cada 60 segundos).

## 5. Ativando as notificações no celular

No topo do dashboard, toque em **"Ativar notificações"** e aceite a
permissão que o navegador pedir. Funciona melhor se você também
"instalar" o dashboard na tela inicial do celular (a maioria dos
navegadores oferece essa opção no menu, algo como "Adicionar à tela
inicial").

> Nota: notificações push exigem uma conexão segura (HTTPS) ou acesso via
> `localhost` — abrindo o dashboard pelo IP da sua rede local, alguns
> navegadores podem recusar ativar essa permissão. Veja
> [Solução de problemas](solucao-de-problemas.md) se isso acontecer.

> Se você já tinha um `plant_config.h` de uma versão anterior, copie o exemplo de
> novo e repasse os seus pinos: cada planta ganhou os campos de luz e lâmpada.

> Se você já tinha gravado uma versão anterior e existe um arquivo `sdkconfig`
> na pasta do firmware, apague-o antes de configurar de novo — ele guarda as
> opções antigas e ignora as novidades do `sdkconfig.defaults` (como o
> watchdog do nó de sensores).

## 6. Acompanhando as plantas fora de casa

Como tudo roda localmente, para ver o dashboard longe da sua rede Wi-Fi você
precisa de uma forma de alcançar sua casa pela internet. A opção mais
simples e segura é uma VPN pessoal como o [Tailscale](https://tailscale.com/),
instalada tanto no computador que roda o backend quanto no celular — ela cria
uma rede privada entre os seus aparelhos, sem expor nada publicamente na
internet.

Para usar a horta dentro do app da família, com o login dele, veja [Acesso de fora](acesso-de-fora.md).

## 7. Deixando o backend rodando sozinho

Rodar `java -jar ...` num terminal só dura enquanto o terminal estiver aberto.
Para o backend subir quando o computador liga e reiniciar se cair, use uma destas opções:

- **Linux/Raspberry Pi com systemd:** copie `deploy/plant-monitor.service` e siga as
  instruções no cabeçalho do arquivo (cria um usuário, compila e ativa o serviço).
  Aproveite para ativar a rede de emergência: veja [Sem energia ou internet](sem-energia-ou-internet.md).
- **Docker:** na raiz do repositório,
  `docker build -t plant-monitor .` e depois
  `docker run -d --restart unless-stopped -p 3000:3000 -e TZ=America/Sao_Paulo -v plant-data:/app/backend/data plant-monitor`.
  O `TZ` é o seu fuso horário: sem ele as lâmpadas acendem na hora errada.
  O volume `plant-data` guarda o banco e as fotos.

As opções (porta, chave de API, por quantos dias guardar fotos e leituras) ficam em
variáveis de ambiente — veja `deploy/plant-monitor.env.example`. Por padrão,
leituras são guardadas por 90 dias, fotos por 30 e eventos por 180; a limpeza roda sozinha uma vez por dia.

## 8. Protegendo os ESP32 com uma chave de API (opcional)

Por padrão, qualquer aparelho na sua rede Wi-Fi pode enviar leituras ao backend.
Para exigir uma senha dos dispositivos:

1. Defina `DEVICE_API_KEY=uma-senha-longa` no ambiente do backend.
2. Em cada firmware (`idf.py menuconfig`), preencha **Chave de API** com a mesma senha e grave de novo.

O dashboard continua sem login: use só dentro da sua rede, via VPN (etapa 6) ou pelo
[app da família](acesso-de-fora.md), nunca
exposto direto na internet.

---

## Testando sem nenhum hardware

Quer ver o sistema funcionando antes de comprar ou montar qualquer coisa?
Depois de seguir só a etapa 1 (backend), abra um segundo terminal:

```bash
cd backend
java -jar target/plant-monitor-backend.jar simulate
```

Isso cria duas plantas de teste e começa a enviar leituras falsas a cada
poucos segundos — abra o dashboard e veja os números e os gráficos mudando
ao vivo, exatamente como aconteceria com o ESP32 de verdade.

Esse modo só finge as leituras. Para testar o programa do ESP32 de verdade, use o
[simulador com Docker](simulador.md).

---

Tudo pronto? Veja [Usando o dashboard](usando-o-dashboard.md) para conhecer
cada função da tela.
