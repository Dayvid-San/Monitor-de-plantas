const state = { plants: new Map() }; // id -> { data, chart, cardEl }

const grid = document.getElementById('plants-grid');
const emptyState = document.getElementById('empty-state');
const template = document.getElementById('plant-card-template');
const statusEl = document.getElementById('connection-status');

function healthLabelPt(label) {
  return { saudavel: 'Saudável', atencao: 'Atenção', critico: 'Crítico' }[label] || 'Sem análise';
}

function moistureClass(pct, min, max) {
  if (pct === null || pct === undefined) return '';
  if (pct < min) return 'stat__moisture--low';
  if (pct > max) return 'stat__moisture--high';
  return 'stat__moisture--ok';
}

function toUtcDate(ts) {
  return new Date(ts.endsWith('Z') ? ts : ts + 'Z');
}

function relativeTime(isoTs) {
  if (!isoTs) return 'sem leituras ainda';
  const diffMs = Date.now() - toUtcDate(isoTs).getTime();
  const mins = Math.round(diffMs / 60000);
  if (mins < 1) return 'agora mesmo';
  if (mins < 60) return `há ${mins} min`;
  const hours = Math.round(mins / 60);
  return `há ${hours}h`;
}

async function api(path, options = {}) {
  const res = await fetch(`/api${path}`, {
    headers: { 'Content-Type': 'application/json' },
    ...options,
  });
  if (!res.ok) {
    const body = await res.json().catch(() => ({}));
    throw new Error(body.error || `Erro ${res.status} em ${path}`);
  }
  if (res.status === 204) return null;
  return res.json();
}

function createChart(canvas) {
  return new Chart(canvas.getContext('2d'), {
    type: 'line',
    data: {
      labels: [],
      datasets: [
        {
          label: 'Umidade (%)',
          data: [],
          borderColor: '#2e7d32',
          backgroundColor: 'rgba(46,125,50,0.15)',
          tension: 0.3,
          fill: true,
          pointRadius: 0,
        },
        {
          label: 'Rega',
          data: [], // umidade nos pontos em que houve rega, null nos demais
          showLine: false,
          pointRadius: 5,
          pointBackgroundColor: '#1565c0',
          pointBorderColor: '#1565c0',
        },
      ],
    },
    options: {
      animation: false,
      scales: {
        y: { min: 0, max: 100, ticks: { stepSize: 25 } },
        x: { display: false },
      },
      plugins: { legend: { display: false } },
    },
  });
}

// Pontos de partida por tipo de planta (não por espécie): a % de umidade depende do sensor e
// da terra, então a pessoa ajusta depois de observar algumas regas.
const PROFILES = [
  { name: 'Cacto ou suculenta', moisture_min: 15, moisture_max: 35, light_min: 60, light_start: '07:00', light_end: '19:00' },
  { name: 'Erva de clima seco (alecrim, tomilho, lavanda)', moisture_min: 25, moisture_max: 45, light_min: 60, light_start: '06:00', light_end: '20:00' },
  { name: 'Hortaliça ou erva de folha (alface, manjericão, salsinha)', moisture_min: 45, moisture_max: 70, light_min: 50, light_start: '06:00', light_end: '20:00' },
  { name: 'Fruto (tomate, pimenta, morango)', moisture_min: 40, moisture_max: 65, light_min: 60, light_start: '06:00', light_end: '20:00' },
  { name: 'Folhagem de interior (jiboia, filodendro)', moisture_min: 30, moisture_max: 55, light_min: 25, light_start: '07:00', light_end: '19:00' },
  { name: 'Planta de terra úmida (samambaia, lírio-da-paz)', moisture_min: 45, moisture_max: 70, light_min: 25, light_start: '07:00', light_end: '19:00' },
];

const minutesToTime = (min) => `${String(Math.floor(min / 60)).padStart(2, '0')}:${String(min % 60).padStart(2, '0')}`;
const timeToMinutes = (time) => Number(time.slice(0, 2)) * 60 + Number(time.slice(3, 5));

// --- Vaso: o que ele tem e o que aparece por causa disso ---
const EQUIPMENT = ['has_soil_sensor', 'has_pump', 'has_light_sensor', 'has_lamp', 'has_camera'];

function drawPot(container, has) {
  if (!container.firstElementChild) container.append(document.getElementById('pot-template').content.cloneNode(true));
  const pot = container.firstElementChild;
  for (const item of EQUIPMENT) pot.classList.toggle(item, !!has[item]);
}

// data-needs lista equipamentos: basta o vaso ter um deles para o elemento aparecer
const isNeeded = (el, has) => !el.dataset.needs || el.dataset.needs.split(' ').some((item) => has[item]);

// Um modo que depende de um sensor some junto com ele; se era o escolhido, troca pelo que sobra.
function syncModeOptions(select, has, fallback) {
  for (const option of select.options) {
    const available = !option.dataset.requires || !!has[option.dataset.requires];
    option.hidden = option.disabled = !available;
    if (!available && option.selected) select.value = fallback;
  }
}

function formEquipment(form) {
  return Object.fromEntries(EQUIPMENT.map((item) => [item, form.elements[item].value === '1']));
}

function syncNeedsForm(form) {
  const has = formEquipment(form);
  syncModeOptions(form.water_mode, has, 'manual');
  syncModeOptions(form.lamp_mode, has, 'off');
  form.querySelectorAll('[data-needs], [data-when]').forEach((el) => {
    const [field, modes] = (el.dataset.when || '').split(':');
    const show = isNeeded(el, has) && (!field || modes.split(',').includes(form.elements[field].value));
    el.hidden = !show;
    // campo escondido não pode travar o envio do formulário por validação
    if (el.matches('label')) el.querySelectorAll('input').forEach((input) => { input.disabled = !show; });
  });
  drawPot(form.querySelector('.equipment__pot'), has);
}

document.querySelectorAll('.needs-fields').forEach((slot) => {
  const form = slot.closest('form');
  slot.replaceWith(document.getElementById('needs-fields-template').content.cloneNode(true));
  PROFILES.forEach((p, i) => form.profile.add(new Option(p.name, i)));
  form.profile.addEventListener('change', () => {
    const { name, ...fields } = PROFILES[form.profile.value] || {};
    for (const [field, value] of Object.entries(fields)) form.elements[field].value = value;
  });
  form.addEventListener('change', () => syncNeedsForm(form));
  syncNeedsForm(form);
});

function readNeeds(form) {
  return {
    ...formEquipment(form),
    moisture_min: Number(form.moisture_min.value),
    moisture_max: Number(form.moisture_max.value),
    water_mode: form.water_mode.value,
    water_time_min: timeToMinutes(form.water_time.value),
    water_time2_min: form.water_time2.value ? timeToMinutes(form.water_time2.value) : null,
    water_every_days: Number(form.water_every_days.value),
    water_seconds: Number(form.water_seconds.value),
    light_min: Number(form.light_min.value),
    light_start_min: timeToMinutes(form.light_start.value),
    light_end_min: timeToMinutes(form.light_end.value),
    lamp_mode: form.lamp_mode.value,
  };
}

function waterModeText(plant) {
  if (plant.water_mode === 'moisture') return `quando a umidade cair abaixo de ${plant.moisture_min}%`;
  if (plant.water_mode === 'manual') return 'só quando você mandar';
  const every = plant.water_every_days === 1 ? 'todo dia' : `a cada ${plant.water_every_days} dias`;
  const times = [plant.water_time_min, plant.water_time2_min].filter((t) => t != null).sort((a, b) => a - b).map(minutesToTime);
  return `${every} às ${times.join(' e ')}`;
}

// Aplica no card tudo o que depende dos ajustes do vaso.
function applySettings(plantId, plant) {
  const { card, data } = state.plants.get(plantId);
  Object.assign(data, plant);
  card.querySelectorAll('[data-needs]').forEach((el) => { el.hidden = !isNeeded(el, data); });
  card.querySelector('.plant-card__photo img').hidden = !data.has_camera || !data.photoShown;
  card.querySelector('.plant-card__pot').hidden = !!data.has_camera && !!data.photoShown;
  drawPot(card.querySelector('.plant-card__pot'), data);
  const lampSelect = card.querySelector('.lamp-mode');
  syncModeOptions(lampSelect, data, 'off');
  lampSelect.value = data.lamp_mode;
  card.querySelector('.waterings__mode').textContent = waterModeText(data);
  updateThirsty(plantId);
}

// Sem bomba, ou com rega só manual, ninguém rega sozinho: o painel precisa pedir.
function updateThirsty(plantId) {
  const { card, data, moisture } = state.plants.get(plantId);
  const byHand = !data.has_pump || data.water_mode === 'manual';
  card.querySelector('.thirsty').hidden = !(byHand && data.has_soil_sensor && moisture != null && moisture < data.moisture_min);
}

// --- Ajustes de uma planta (necessidades + calibração) ---
const needsDialog = document.getElementById('needs-dialog');
const needsForm = document.getElementById('needs-form');
const needsError = needsForm.querySelector('.form-error');
const calibrationStatus = needsDialog.querySelector('.calibration__status');
let editingPlantId = null;

function showCalibration(plant) {
  needsDialog.querySelector('.calibration').hidden = !plant.has_soil_sensor && !plant.has_light_sensor;
  needsDialog.querySelectorAll('.calibration__row').forEach((row) => { row.hidden = !isNeeded(row, plant); });
  const done = { dry: plant.soil_raw_dry, wet: plant.soil_raw_wet, dark: plant.light_raw_dark, bright: plant.light_raw_bright };
  needsDialog.querySelectorAll('[data-point]').forEach((btn) => {
    btn.classList.toggle('is-done', done[btn.dataset.point] != null);
  });
}

function openNeedsDialog(plantId) {
  const plant = state.plants.get(plantId).data;
  editingPlantId = plantId;
  needsForm.reset();
  needsForm.querySelector('.dialog__title').textContent = `Vaso: ${plant.name}`;
  for (const item of EQUIPMENT) needsForm.elements[item].value = plant[item] ? '1' : '0';
  for (const field of ['moisture_min', 'moisture_max', 'light_min', 'water_mode', 'water_every_days', 'water_seconds', 'lamp_mode']) {
    needsForm.elements[field].value = plant[field];
  }
  needsForm.water_time.value = minutesToTime(plant.water_time_min);
  needsForm.water_time2.value = plant.water_time2_min == null ? '' : minutesToTime(plant.water_time2_min);
  needsForm.light_start.value = minutesToTime(plant.light_start_min);
  needsForm.light_end.value = minutesToTime(plant.light_end_min);
  syncNeedsForm(needsForm);
  needsError.hidden = true;
  calibrationStatus.textContent = '';
  showCalibration(plant);
  needsDialog.showModal();
}

needsForm.querySelector('.dialog__close').addEventListener('click', () => needsDialog.close());
needsForm.addEventListener('submit', async (e) => {
  e.preventDefault();
  try {
    const plant = await api(`/plants/${editingPlantId}`, { method: 'PATCH', body: JSON.stringify(readNeeds(needsForm)) });
    applySettings(editingPlantId, plant);
    needsDialog.close();
  } catch (err) {
    needsError.textContent = err.message;
    needsError.hidden = false;
  }
});
needsDialog.querySelectorAll('[data-point]').forEach((btn) => {
  btn.addEventListener('click', async () => {
    try {
      const plant = await api(`/plants/${editingPlantId}/calibrate`, {
        method: 'POST',
        body: JSON.stringify({ point: btn.dataset.point }),
      });
      Object.assign(state.plants.get(editingPlantId).data, plant);
      showCalibration(plant);
      calibrationStatus.textContent = `Ponto “${btn.textContent}” gravado. O ESP32 usa os dois pontos a partir da próxima leitura.`;
    } catch (err) {
      calibrationStatus.textContent = err.message;
    }
  });
});

// --- Histórico de regas ---
function wateringText(w) {
  const pct = (v) => (v == null ? '--%' : `${Math.round(v)}%`);
  const when = toUtcDate(w.ts).toLocaleString('pt-BR', { day: '2-digit', month: '2-digit', hour: '2-digit', minute: '2-digit' });
  const why = { manual: 'manual', schedule: 'programada' }[w.reason] || 'automática';
  const later = w.moisture_later == null ? '' : `, ${pct(w.moisture_later)} depois de 10 min`;
  const moisture = w.moisture_before == null && w.moisture_after == null
    ? '' : ` · ${pct(w.moisture_before)} → ${pct(w.moisture_after)}${later}`;
  return `${when} · ${why} · ${Math.round(w.duration_s ?? 0)} s${moisture}`;
}

async function loadWaterings(plantId) {
  const entry = state.plants.get(plantId);
  if (!entry) return;
  const waterings = await api(`/plants/${plantId}/waterings`);
  const items = waterings.slice(0, 5).map((w) => {
    const li = document.createElement('li');
    li.textContent = wateringText(w);
    return li;
  });
  if (!items.length) {
    const li = document.createElement('li');
    li.textContent = 'Nenhuma rega registrada ainda.';
    items.push(li);
  }
  entry.card.querySelector('.waterings__list').replaceChildren(...items);
}

function setLockout(plantId, lockout) {
  const entry = state.plants.get(plantId);
  if (entry) entry.card.querySelector('.lockout').hidden = !lockout;
}

function buildCard(plant) {
  const node = template.content.cloneNode(true);
  const card = node.querySelector('.plant-card');
  card.dataset.plantId = plant.id;

  card.querySelector('.btn-water').addEventListener('click', async () => {
    await api(`/plants/${plant.id}/water-now`, { method: 'POST' });
  });

  card.querySelector('.lamp-mode').addEventListener('change', async (e) => {
    let changed = {};
    try {
      changed = await api(`/plants/${plant.id}`, { method: 'PATCH', body: JSON.stringify({ lamp_mode: e.target.value }) });
    } catch (err) {
      alert(err.message);
    }
    applySettings(plant.id, changed); // em caso de erro, volta a mostrar o modo que está valendo
  });

  card.querySelector('.btn-edit').addEventListener('click', () => openNeedsDialog(plant.id));

  card.querySelector('.btn-delete').addEventListener('click', async () => {
    if (!confirm(`Remover "${plant.name}"? O histórico será apagado.`)) return;
    await api(`/plants/${plant.id}`, { method: 'DELETE' });
    card.remove();
    state.plants.delete(plant.id);
    updateEmptyState();
  });

  grid.appendChild(card);
  const chart = createChart(card.querySelector('.plant-card__chart'));
  return { card, chart };
}

function updateCardStats(plantId, reading) {
  const entry = state.plants.get(plantId);
  if (!entry) return;
  const { card, data } = entry;
  entry.moisture = reading.moisture_pct;
  updateThirsty(plantId);

  const moistureEl = card.querySelector('.stat__moisture');
  moistureEl.textContent = reading.moisture_pct != null ? `${Math.round(reading.moisture_pct)}%` : '--%';
  moistureEl.className = `stat__value stat__moisture ${moistureClass(reading.moisture_pct, data.moisture_min, data.moisture_max)}`;

  card.querySelector('.stat__temp').textContent = reading.temp_c != null ? `${reading.temp_c.toFixed(1)}°C` : '--°C';
  card.querySelector('.stat__humidity').textContent = reading.humidity_pct != null ? `${Math.round(reading.humidity_pct)}%` : '--%';
  card.querySelector('.stat__light').textContent = reading.light_pct != null ? `${Math.round(reading.light_pct)}%` : '--%';
  card.querySelector('.stat__lamp').textContent = reading.lamp_on ? 'Acesa' : 'Apagada';
  card.querySelector('.plant-card__updated').textContent = `Última leitura: ${relativeTime(reading.ts)}`;

  const chart = entry.chart;
  chart.data.labels.push(toUtcDate(reading.ts).toLocaleTimeString('pt-BR', { hour: '2-digit', minute: '2-digit' }));
  chart.data.datasets[0].data.push(reading.moisture_pct);
  chart.data.datasets[1].data.push(reading.pump_active ? reading.moisture_pct : null);
  if (chart.data.labels.length > 100) {
    chart.data.labels.shift();
    chart.data.datasets[0].data.shift();
    chart.data.datasets[1].data.shift();
  }
  chart.update('none');
}

function updateCardPhoto(plantId, photo) {
  const entry = state.plants.get(plantId);
  if (!entry) return;
  const img = entry.card.querySelector('.plant-card__photo img');
  img.src = photo.url;
  entry.data.photoShown = true;
  applySettings(plantId, {});

  const badge = entry.card.querySelector('.health-badge');
  badge.textContent = healthLabelPt(photo.health_label);
  badge.className = `health-badge health-badge--${photo.health_label}`;
}

function updateEmptyState() {
  emptyState.hidden = state.plants.size > 0;
}

async function loadHistory(plantId, chart) {
  const readings = await api(`/plants/${plantId}/history?hours=48`);
  chart.data.labels = readings.map((r) =>
    toUtcDate(r.ts).toLocaleTimeString('pt-BR', { hour: '2-digit', minute: '2-digit' })
  );
  chart.data.datasets[0].data = readings.map((r) => r.moisture_pct);
  chart.data.datasets[1].data = readings.map((r) => (r.pump_active ? r.moisture_pct : null));
  chart.update('none');
}

async function loadPlants() {
  const plants = await api('/plants');
  for (const plant of plants) {
    const { card, chart } = buildCard(plant);
    state.plants.set(plant.id, { data: plant, card, chart });

    card.querySelector('.plant-card__name').textContent = plant.name;
    card.querySelector('.plant-card__species').textContent = plant.species || '';
    applySettings(plant.id, plant);
    setLockout(plant.id, plant.water_lockout);

    if (plant.latest_reading) updateCardStats(plant.id, plant.latest_reading);
    if (plant.latest_photo) updateCardPhoto(plant.id, { url: `/photos/${plant.latest_photo.filepath}`, health_label: plant.latest_photo.health_label });

    loadHistory(plant.id, chart).catch(() => {});
    loadWaterings(plant.id).catch(() => {});
  }
  updateEmptyState();
}

// --- Formulário de nova planta ---
const newPlantPanel = document.getElementById('new-plant-panel');
document.getElementById('btn-new-plant').addEventListener('click', () => {
  newPlantPanel.hidden = !newPlantPanel.hidden;
});
document.getElementById('btn-cancel-new-plant').addEventListener('click', () => {
  newPlantPanel.hidden = true;
});
document.getElementById('new-plant-form').addEventListener('submit', async (e) => {
  e.preventDefault();
  const form = e.target;
  const payload = {
    name: form.name.value,
    species: form.species.value || null,
    device_id: form.device_id.value,
    channel: Number(form.channel.value),
    ...readNeeds(form),
  };
  let plant;
  try {
    plant = await api('/plants', { method: 'POST', body: JSON.stringify(payload) });
  } catch (err) {
    alert(err.message);
    return;
  }
  const { card, chart } = buildCard(plant);
  state.plants.set(plant.id, { data: plant, card, chart });
  card.querySelector('.plant-card__name').textContent = plant.name;
  card.querySelector('.plant-card__species').textContent = plant.species || '';
  applySettings(plant.id, plant);
  loadWaterings(plant.id).catch(() => {});
  updateEmptyState();
  form.reset();
  syncNeedsForm(form);
  newPlantPanel.hidden = true;
});

// --- WebSocket (tempo real) ---
// WebSocket puro (não Socket.IO) — o backend Java fala esse protocolo direto,
// sem uma lib de compatibilidade. Mensagens chegam como {type, payload}.
let ws;
let reconnectDelay = 1000;

function connectWs() {
  const protocol = location.protocol === 'https:' ? 'wss:' : 'ws:';
  ws = new WebSocket(`${protocol}//${location.host}/ws`);

  ws.addEventListener('open', () => {
    statusEl.textContent = 'ao vivo';
    statusEl.className = 'status status--online';
    reconnectDelay = 1000;
  });

  ws.addEventListener('close', () => {
    statusEl.textContent = 'desconectado';
    statusEl.className = 'status status--offline';
    setTimeout(connectWs, reconnectDelay);
    reconnectDelay = Math.min(reconnectDelay * 2, 30000);
  });

  ws.addEventListener('error', () => ws.close());

  ws.addEventListener('message', (event) => {
    const { type, payload } = JSON.parse(event.data);
    if (type === 'reading:new') {
      updateCardStats(payload.plant_id, payload);
    } else if (type === 'photo:new') {
      if (payload.plant_id) updateCardPhoto(payload.plant_id, payload);
    } else if (type === 'watering:new') {
      loadWaterings(payload.plant_id).catch(() => {});
    } else if (type === 'plant:lamp-mode') {
      if (state.plants.has(payload.plant_id)) applySettings(payload.plant_id, { lamp_mode: payload.lamp_mode });
    } else if (type === 'plant:lockout') {
      setLockout(payload.plant_id, payload.water_lockout);
    } else if (type === 'event:new') {
      console.log('[evento]', payload.type, payload.message);
    }
  });
}

connectWs();

// --- Notificações push ---
function urlBase64ToUint8Array(base64String) {
  const padding = '='.repeat((4 - (base64String.length % 4)) % 4);
  const base64 = (base64String + padding).replace(/-/g, '+').replace(/_/g, '/');
  const rawData = atob(base64);
  return Uint8Array.from([...rawData].map((c) => c.charCodeAt(0)));
}

document.getElementById('btn-notifications').addEventListener('click', async () => {
  try {
    if (!('serviceWorker' in navigator) || !('PushManager' in window)) {
      alert('Este navegador não suporta notificações push.');
      return;
    }
    const permission = await Notification.requestPermission();
    if (permission !== 'granted') return;

    const registration = await navigator.serviceWorker.register('/sw.js');
    const { publicKey } = await api('/push/public-key');
    const subscription = await registration.pushManager.subscribe({
      userVisibleOnly: true,
      applicationServerKey: urlBase64ToUint8Array(publicKey),
    });
    await fetch('/api/push/subscribe', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(subscription.toJSON()),
    });
    alert('Notificações ativadas!');
  } catch (err) {
    console.error(err);
    alert('Não foi possível ativar notificações: ' + err.message);
  }
});

loadPlants().catch((err) => console.error('Erro ao carregar plantas:', err));
