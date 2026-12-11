// Domaćinstvo uživo: ko je u kupovini, šta je kupio i šta su ukućani dodali.
// Bez push servisa: dok je stranica otvorena, pregledač pita server na 15
// sekundi (samo ako je u domaćinstvu). Kad je kupovina u toku na ovom
// telefonu, javlja i dokle je stigla.

import { api } from './api.js';
import { saved } from './storage.js';
import { purchaseItems } from './shared.js';

const POLL_MS = 15000;
const HEARTBEAT_MS = 120000;

/** Ko je sada u kupovini (bez ovog pregledača) i poslednje što je server rekao. */
const household = { shared: null, trips: [], mine: null, lastHeartbeat: 0, addedBy: {} };
const listeners = new Set();
let timer = null;
let polling = false;

/** Ekran (spisak, kupovina) se prijavljuje da čuje novo; vraća odjavu. */
function onHousehold(listener) {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

const who = event => (event.who && event.who.trim()) || 'Ukućanin';

/** Kratko „šta je novo", kao obaveštenje na Androidu, ali u stranici. */
function describe(events) {
  const lines = [];
  const byPerson = new Map();
  for (const event of events) {
    if (event.kind === 'ITEM_ADDED' || event.kind === 'ITEM_REMOVED') {
      const key = `${event.deviceId}-${event.kind}`;
      if (!byPerson.has(key)) byPerson.set(key, { event, names: [] });
      if (event.itemName) byPerson.get(key).names.push(event.itemName);
    }
  }
  for (const { event, names } of byPerson.values()) {
    const shown = names.slice(0, 3).join(', ') + (names.length > 3 ? ` i još ${names.length - 3}` : '');
    lines.push(`${who(event)}: ${event.kind === 'ITEM_ADDED' ? 'dodato na spisak' : 'skinuto sa spiska'} — ${shown}`);
  }
  for (const event of events.filter(e => e.kind === 'TRIP_STARTED' || e.kind === 'TRIP_ENDED')) {
    lines.push(event.kind === 'TRIP_STARTED'
      ? `${who(event)} je u kupovini${event.storeLabel ? ` (${event.storeLabel})` : ''}. Dodaj ako nešto fali.`
      : `${who(event)}: kupovina završena, kupljeno ${event.boughtCount ?? 0} od ${event.itemsTotal ?? 0}.`);
  }
  return lines;
}

/** Jedno pitanje serveru; ekrani dobijaju događaje i ko je u kupovini. */
async function poll() {
  if (polling) return;
  polling = true;
  try {
    if (household.shared == null) {
      const state = await api('GET', 'accounts/household');
      household.shared = Boolean(state?.shared);
    }
    if (!household.shared) return;
    const after = saved.get('householdAfter');
    const live = await api('GET', `accounts/household/live${after == null ? '' : `?after=${after}`}`);
    saved.set('householdAfter', live.latestEventId);
    household.trips = (live.trips || []).filter(trip => !trip.me);
    household.mine = (live.trips || []).find(trip => trip.me) || null;
    await heartbeat();
    const events = live.events || [];
    events.filter(e => e.kind === 'ITEM_ADDED' && e.itemId != null).forEach(e => { household.addedBy[e.itemId] = who(e); });
    listeners.forEach(listener => listener({ events, lines: describe(events), trips: household.trips }));
  } catch {
    // Bez mreže: sledeći krug.
  } finally {
    polling = false;
  }
}

function tick() {
  clearTimeout(timer);
  if (document.visibilityState === 'visible') poll();
  timer = setTimeout(tick, POLL_MS);
}

/** Počinje kad se stranica otvori; dok je u pozadini ne pita ništa. */
function startHousehold() {
  if (timer) return;
  document.addEventListener('visibilitychange', () => { if (document.visibilityState === 'visible') tick(); });
  tick();
}

/** Posle pridruživanja ili izlaska: iznova se pita da li je pregledač u domaćinstvu. */
function resetHousehold() {
  household.shared = null;
  household.trips = [];
  household.mine = null;
  saved.set('householdAfter', null);
}

// ---------- Kupovina na ovom telefonu ----------

/** Kupljeno: planirane stavke i dodate posle plana. */
function tripProgress(purchase) {
  const planned = purchaseItems(purchase);
  const extra = Object.keys(purchase.extra || {});
  const bought = [
    ...planned.filter(i => purchase.checked[i.itemId]).map(i => Number(i.itemId)),
    ...extra.filter(id => purchase.extra[id]).map(Number)
  ];
  return { itemsTotal: planned.length + extra.length, boughtItemIds: bought, missingItemIds: [] };
}

function storeLabel(purchase) {
  const stores = [...(purchase.scenario.stores || [])].sort((a, b) => a.stopOrder - b.stopOrder);
  if (!stores.length) return null;
  if (stores.length === 1) return [stores[0].retailerName, stores[0].address].filter(Boolean).join(', ').slice(0, 120);
  return stores.map(s => s.retailerName).join(' → ').slice(0, 120);
}

/** Najava kupovine, jednom po kupovini; posle samo napredak. */
async function shareTrip(purchase) {
  if (!purchase) return;
  if (household.shared == null) await poll();
  if (!household.shared) return;
  try {
    if (purchase.tripShared && household.mine) {
      await api('PUT', 'accounts/household/trip', tripProgress(purchase));
    } else {
      const stores = [...(purchase.scenario.stores || [])].sort((a, b) => a.stopOrder - b.stopOrder);
      household.mine = await api('POST', `shopping-lists/${purchase.listId}/trip`, {
        storeId: stores[0]?.storeId ?? null,
        storeLabel: storeLabel(purchase),
        ...tripProgress(purchase)
      });
      const current = saved.get('purchase');
      if (current && current.startedAt === purchase.startedAt) saved.set('purchase', { ...current, tripShared: true });
    }
    household.lastHeartbeat = Date.now();
  } catch {
    // Bez mreže u radnji: javlja se sa sledećim krugom.
  }
}

/** Kupovina još traje: na dva minuta, i kad server ne zna za nju, najavi ponovo. */
async function heartbeat() {
  const purchase = saved.get('purchase');
  if (!purchase || Date.now() - household.lastHeartbeat < HEARTBEAT_MS) return;
  if (!household.mine) purchase.tripShared = false;
  await shareTrip(purchase);
}

async function endTrip() {
  if (!household.shared) return;
  household.mine = null;
  try { await api('DELETE', 'accounts/household/trip'); } catch { /* server je zatvara sam posle pola sata */ }
}

export { endTrip, household, onHousehold, poll as pollHousehold, resetHousehold, shareTrip, startHousehold, tripProgress };
