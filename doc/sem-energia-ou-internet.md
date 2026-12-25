[← Voltar ao índice](README.md)

# Quando falta internet, Wi-Fi ou energia

O monitor foi feito para continuar sozinho. Você não precisa mudar nada na hora do problema.

| O que caiu | O que acontece | Onde ver a horta |
|---|---|---|
| Só a internet | Nada muda dentro de casa. O acesso de fora para até ela voltar. | Painel de sempre, no Wi-Fi de casa |
| O roteador | Em cerca de 1 minuto, o computador cria uma rede com o mesmo nome e a mesma senha da sua. | Painel de sempre, no mesmo endereço |
| O roteador e o computador | Em cerca de 3 minutos, o ESP32 cria a rede **Horta-XXXX**. | `http://192.168.4.1`, ligado à rede Horta-XXXX |
| A energia do ESP32 | Bombas e lâmpadas desligam. Ao religar, ele usa os últimos ajustes guardados. | Painel de sempre, quando tudo voltar |

Quando o roteador e o servidor voltam, as redes de emergência se fecham sozinhas. As regas e leituras
feitas nesse meio-tempo (até 48 horas) entram no histórico do painel, desde que o ESP32 não tenha ficado sem energia.

## Preparando o computador (uma vez só)

Funciona em Debian, Linux Mint, Ubuntu, Arch e derivados que usem o NetworkManager, que já vem no Mint.
O computador precisa ter **placa Wi-Fi**, mesmo que use cabo no dia a dia, e o monitor precisa estar
instalado como serviço ([instalação](instalacao.md), etapa 7).

1. No Arch e derivados, instale o `dnsmasq` (`sudo pacman -S dnsmasq`), sem ativar o serviço dele. No Mint ele já costuma vir (`dnsmasq-base`).
2. Na pasta do projeto, rode:

   ```bash
   sudo install -m 755 deploy/horta-wifi.sh /usr/local/bin/horta-wifi
   sudo install -m 644 deploy/horta-wifi.service /etc/systemd/system/
   sudo systemctl daemon-reload && sudo systemctl enable --now horta-wifi
   ```

3. Só se o computador usa cabo e nunca entrou no Wi-Fi de casa, crie `/etc/horta-wifi.env`:

   ```
   HORTA_SSID="nome do seu Wi-Fi"
   HORTA_SENHA="senha do seu Wi-Fi"
   ```

   E proteja o arquivo: `sudo chmod 600 /etc/horta-wifi.env && sudo systemctl restart horta-wifi`.

Para testar, desligue o roteador da tomada e espere uns 2 minutos. `journalctl -u horta-wifi -f` mostra o que está acontecendo.

Com a rede de emergência no ar, o computador sai dela por alguns segundos a cada 10 minutos para ver se
o roteador voltou. Por isso a volta ao normal pode levar até 10 minutos. Se o firewall (`ufw`) estiver
ativo, libere a placa Wi-Fi: `sudo ufw allow in on wlan0` (troque `wlan0` pelo nome da sua).

## Preparando o ESP32 (uma vez só)

No `idf.py menuconfig`, preencha **Senha da rede de emergência**, com pelo menos 8 caracteres e diferente
da senha do seu Wi-Fi, e grave de novo. Sem senha, essa rede fica desligada.

Para usar: ligue o celular à rede **Horta-XXXX** e abra `http://192.168.4.1`. Dá para ver umidade e luz,
regar e controlar as lâmpadas. Se o celular avisar que a rede não tem internet, escolha continuar
conectado; se a página não abrir, desligue os dados móveis. O que você mudar nas lâmpadas por ali vale
até o servidor voltar. Depois disso, vale o que está no painel.

## O que ligar num nobreak

Num apagão, só funciona o que tiver energia:

1. **ESP32:** o mais importante. Gasta pouco, e um power bank que não desligue sozinho com pouca carga já serve.
2. **Bombas:** precisam da própria fonte no nobreak ou numa bateria. Sem isso, o ESP32 só monitora.
3. **Computador e roteador:** mantêm o painel completo e o histórico. Um notebook já tem bateria.
4. **Lâmpadas:** melhor deixar fora, porque gastam muito.

Na BIOS do computador, ative a opção de ligar sozinho quando a energia volta (*Restore on AC Power Loss*),
e desligue a suspensão automática nas configurações de energia do Linux.

Se o ESP32 religar enquanto o servidor ainda está fora, ele não sabe que horas são. Até o servidor voltar,
ou até alguém abrir a página de emergência no celular (que acerta o relógio dele), as lâmpadas ficam
apagadas e os vasos de rega programada são regados pela umidade mínima.
