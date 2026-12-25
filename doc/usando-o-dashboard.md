[← Voltar ao índice](README.md)

# Usando o dashboard

Depois de [instalado](instalacao.md), o dashboard é a tela que você vai
abrir no dia a dia para acompanhar as plantas. Esta página explica cada
parte dela.

## Barra do topo

- **Indicador "ao vivo" / "desconectado"** — mostra se o navegador está
  recebendo atualizações em tempo real do backend. Se ficar "desconectado"
  por muito tempo, confira se o computador que roda o backend está ligado e
  na rede.
- **"Ativar notificações"** — liga os avisos push no celular (veja a etapa 5
  da [instalação](instalacao.md)).
- **"+ Novo vaso"** — abre o formulário de cadastro.

## Cadastrando uma planta

Ao clicar em "+ Novo vaso", preencha:

- **Nome** — como você quer identificar a planta (ex. "Samambaia da sala").
- **Espécie** — opcional, só para referência.
- **Device ID** — o nome do ESP32 que cuida dessa planta (definido na
  instalação do firmware).
- **Canal** — o número dessa planta dentro daquele ESP32 (0 para a primeira,
  1 para a segunda, e assim por diante).
- **O que este vaso tem** — marque "Tem" ou "Não tem" para sensor de umidade,
  bomba, sensor de luz, lâmpada e câmera. O desenho do vaso acompanha, e o painel
  só mostra e controla o que existe. Um vaso sem bomba continua monitorado e avisa
  no card quando a terra está seca.
- **Tipo de planta** — preenche os campos abaixo com um ponto de partida.
  Observe algumas regas e ajuste: a faixa certa depende da terra e do sensor.
- **Umidade mínima/máxima** — os limiares que definem quando a rega
  automática liga e desliga.
- **Quando regar** — quando a terra secar (pela umidade), em horário fixo (até
  dois horários, todo dia ou a cada alguns dias) ou só quando você mandar. Um
  horário que já passou no momento em que você salva só vale no próximo dia de rega.
- **Lâmpada** — acende quando falta luz, fica acesa em horário fixo, acesa agora
  ou apagada.

## O card de cada planta

Cada planta cadastrada aparece como um cartão com:

- **Selo de saúde** (canto superior direito) — "Saudável", "Atenção" ou
  "Crítico", baseado na cor da última foto (se você tiver uma câmera
  instalada). Sem câmera, esse selo simplesmente não aparece.
- **Foto mais recente** — a última imagem enviada pela câmera dessa planta.
- **Quatro indicadores**: umidade do solo, temperatura, umidade do ar e luz.
  O número da umidade do solo muda de cor: vermelho quando está abaixo do
  mínimo configurado, azul quando está acima do máximo, e na cor normal
  quando está na faixa ideal.
- **Gráfico** — mostra a variação da umidade do solo nas últimas horas. Os
  pontos azuis são as regas.
- **Últimas regas** — quando, automática ou manual, quantos segundos, e a
  umidade antes, logo depois e cerca de 10 minutos depois.
- **Aviso de rega suspensa** — aparece quando a bomba ligou 3 vezes e a
  umidade não subiu.
- **Data da última leitura** — para você saber se os dados estão realmente
  atualizados.

### Botões do card

- **💧 Regar agora** — pede uma rega manual imediata. O ESP32 verifica por
  esse pedido a cada poucos segundos, então pode levar um pouquinho para a
  bomba realmente ligar.
- **Lâmpada** — escolha entre **Quando falta luz** (dentro do horário), **Em
  horário fixo**, **Acesa** e **Apagada**. A troca chega ao ESP32 em cerca de 10 segundos.
  Acesa na mão, ela volta sozinha para o modo anterior depois de 12 horas, porque
  as plantas também precisam de escuro. Em “Quando falta luz”, uma piscada de 1 segundo
  a cada 30 minutos é normal: é o sistema medindo a luz natural.
- **Ajustar** — muda os equipamentos, a rega e a luz desse vaso, sem
  precisar reprogramar o ESP32. É também onde se **calibram os sensores**:
  primeiro salve o vaso com rega "Só quando eu mandar" e lâmpada "Apagada", para a bomba não ligar com o
  sensor fora da terra. Depois grave o sensor de umidade seco ao ar e na água,
  e o de luz no escuro e no sol forte, esperando 2 minutos antes de cada toque.
- **Remover** — apaga a planta e todo o histórico de leituras dela do
  dashboard (as fotos já tiradas continuam guardadas, só perdem o vínculo
  com essa planta).

## Notificações que você pode receber

- A terra de uma planta está seca há muito tempo e a rega automática não
  está dando conta.
- A bomba ligou várias vezes seguidas, mas a umidade não está subindo —
  sinal de que o reservatório pode estar vazio ou a mangueira entupida.
- Uma foto recente indica que a planta pode estar com problema (folhas
  amareladas/secas).
- Um dos ESP32 parou de mandar dados há mais de 30 minutos.

---

Se algo não estiver se comportando como o esperado, veja
[Solução de problemas](solucao-de-problemas.md).
