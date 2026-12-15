// Month, week and day views. Pure rendering: callbacks in `ctx` handle clicks.
//   ctx = { date, events, onOpenDay(date), onOpenEvent(event), onNewAt(date) }
// `events` has the occurrences of repeating events, not the series themselves.

// ---- Dates (local time; weeks start on Monday) ----

const pad = (n) => String(n).padStart(2, "0");
export const ymd = (d) => `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
export function parseYmd(s) {
  const [y, m, d] = s.split("-").map(Number);
  return new Date(y, m - 1, d);
}
export const startOfDay = (d) => new Date(d.getFullYear(), d.getMonth(), d.getDate());
export function addDays(d, n) {
  const r = new Date(d); // setDate keeps the clock time across summer/winter time changes
  r.setDate(r.getDate() + n);
  return r;
}
export const startOfWeek = (d) => addDays(startOfDay(d), -((d.getDay() + 6) % 7));
export const sameDay = (a, b) => ymd(a) === ymd(b);

/// [start, end) of an event as local Dates. All-day events span whole days.
export function eventRange(ev) {
  return ev.all_day ? [parseYmd(ev.start), parseYmd(ev.end)] : [new Date(ev.start), new Date(ev.end)];
}

/// Events overlapping the given day, all-day ones first, then by start time.
export function eventsOn(events, day) {
  const dayStart = startOfDay(day);
  const dayEnd = addDays(dayStart, 1);
  return events
    .filter((ev) => {
      const [s, e] = eventRange(ev);
      return s < dayEnd && (e > dayStart || (+s === +e && s >= dayStart));
    })
    .sort((a, b) => b.all_day - a.all_day || eventRange(a)[0] - eventRange(b)[0]);
}

// ---- Formatting (in the phone's language) ----

const fmt = (opts) => new Intl.DateTimeFormat(undefined, opts);
const fmtTime = fmt({ hour: "numeric", minute: "2-digit" });
const fmtHour = fmt({ hour: "numeric" });
const fmtWeekday = fmt({ weekday: "short" });
export const formatTime = (d) => fmtTime.format(d);

export function title(view, date) {
  if (view === "month") return fmt({ month: "long", year: "numeric" }).format(date);
  if (view === "day") return fmt({ weekday: "short", day: "numeric", month: "short", year: "numeric" }).format(date);
  const start = startOfWeek(date);
  const end = addDays(start, 6);
  const f = fmt({ day: "numeric", month: "short" });
  return `${f.format(start)} – ${f.format(end)} ${end.getFullYear()}`;
}

// ---- DOM helper ----

function h(tag, attrs = {}, ...children) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (k.startsWith("on")) el.addEventListener(k.slice(2), v);
    else if (k === "style") Object.assign(el.style, v);
    else if (v !== false && v != null) el.setAttribute(k, v === true ? "" : v);
  }
  el.append(...children.flat().filter((c) => c != null)); // strings become text, never HTML
  return el;
}

/// "↻" after the title of a repeating event's occurrence.
const repeatMark = (ev) => (ev.repeat ? h("span", { class: "repeat-mark", title: "Repeats" }, "↻") : null);

function chip(ev, ctx, day) {
  const [s] = eventRange(ev);
  const showTime = !ev.all_day && sameDay(s, day);
  return h("button", {
    class: `chip${ev.all_day ? " all-day" : ""}`,
    onclick: (e) => {
      e.stopPropagation();
      ctx.onOpenEvent(ev);
    },
  }, showTime ? h("span", { class: "chip-time" }, formatTime(s)) : null, ev.title, repeatMark(ev));
}

// ---- Month ----

const MAX_CHIPS = 3;

export function renderMonth(root, ctx) {
  const first = new Date(ctx.date.getFullYear(), ctx.date.getMonth(), 1);
  const start = startOfWeek(first);
  const today = new Date();

  const head = Array.from({ length: 7 }, (_, i) => h("div", { class: "month-weekday" }, fmtWeekday.format(addDays(start, i))));
  const cells = Array.from({ length: 42 }, (_, i) => {
    const day = addDays(start, i);
    const list = eventsOn(ctx.events, day);
    const shown = list.length > MAX_CHIPS ? list.slice(0, MAX_CHIPS - 1) : list;
    return h("div", {
      class: ["month-cell", day.getMonth() !== first.getMonth() && "other-month", sameDay(day, today) && "today"].filter(Boolean).join(" "),
      onclick: () => ctx.onOpenDay(day),
    },
      h("span", { class: "month-daynum" }, day.getDate()),
      shown.map((ev) => chip(ev, ctx, day)),
      list.length > shown.length ? h("span", { class: "more" }, `+${list.length - shown.length}`) : null,
    );
  });
  root.replaceChildren(h("div", { class: "month" }, head, cells));
}

// ---- Week and day: a 24-hour time grid ----

const HOUR_PX = 48;
const MIN_EVENT_MINUTES = 22; // so short events stay tappable

export const renderWeek = (root, ctx) =>
  renderTimeGrid(root, ctx, Array.from({ length: 7 }, (_, i) => addDays(startOfWeek(ctx.date), i)));
export const renderDay = (root, ctx) => renderTimeGrid(root, ctx, [startOfDay(ctx.date)]);

function minutesOfDay(d) {
  return d.getHours() * 60 + d.getMinutes();
}

/// Position the day's timed events; overlapping ones share the width side by side.
function layout(events, day) {
  const items = events.map((ev) => {
    const [s, e] = eventRange(ev);
    const top = sameDay(s, day) ? minutesOfDay(s) : 0; // started on an earlier day
    const bottom = sameDay(e, day) ? minutesOfDay(e) : 1440; // ends on a later day
    return { ev, top, bottom: Math.max(bottom, top + MIN_EVENT_MINUTES) };
  });
  items.sort((a, b) => a.top - b.top || b.bottom - a.bottom);

  let cluster = [];
  let columns = []; // end minute of the last event in each column
  let clusterEnd = -1;
  const finish = () => cluster.forEach((it) => (it.columns = columns.length));
  for (const it of items) {
    if (it.top >= clusterEnd) {
      finish();
      cluster = [];
      columns = [];
    }
    let col = columns.findIndex((end) => end <= it.top);
    if (col === -1) col = columns.push(0) - 1;
    columns[col] = it.bottom;
    it.column = col;
    cluster.push(it);
    clusterEnd = Math.max(clusterEnd, it.bottom);
  }
  finish();
  return items;
}

function renderTimeGrid(root, ctx, days) {
  const today = new Date();
  const multi = days.length > 1;

  const header = multi
    ? h("div", { class: "tg-row tg-head" }, h("div", { class: "gutter" }),
        days.map((d) => h("button", {
          class: `tg-dayhead${sameDay(d, today) ? " today" : ""}`,
          onclick: () => ctx.onOpenDay(d),
        }, h("span", {}, fmtWeekday.format(d)), h("strong", {}, d.getDate()))))
    : null;

  const allDayLists = days.map((d) => eventsOn(ctx.events, d).filter((ev) => ev.all_day));
  const allDay = allDayLists.some((l) => l.length)
    ? h("div", { class: "tg-row tg-allday" }, h("div", { class: "gutter" }, "all day"),
        days.map((d, i) => h("div", { class: "tg-allday-col" }, allDayLists[i].map((ev) => chip(ev, ctx, d)))))
    : null;

  const hours = h("div", { class: "gutter tg-hours" },
    Array.from({ length: 24 }, (_, i) =>
      h("span", { style: { top: `${i * HOUR_PX}px` } }, i ? fmtHour.format(new Date(2000, 0, 1, i)) : "")));

  const columns = days.map((day) => {
    const timed = eventsOn(ctx.events, day).filter((ev) => !ev.all_day);
    const col = h("div", {
      class: "tg-col",
      onclick: (e) => {
        // Tap on an empty slot: new event at that hour.
        const hour = Math.floor(e.offsetY / HOUR_PX);
        const at = new Date(day);
        at.setHours(Math.min(hour, 23), 0, 0, 0);
        ctx.onNewAt(at);
      },
    });
    for (const { ev, top, bottom, column, columns: n } of layout(timed, day)) {
      const [s, e] = eventRange(ev);
      col.append(h("button", {
        class: "tg-event",
        style: {
          top: `${(top / 60) * HOUR_PX}px`,
          height: `${((bottom - top) / 60) * HOUR_PX - 2}px`,
          left: `${(column / n) * 100}%`,
          width: `calc(${100 / n}% - 2px)`,
        },
        onclick: (evt) => {
          evt.stopPropagation();
          ctx.onOpenEvent(ev);
        },
      }, h("strong", {}, ev.title, repeatMark(ev)), h("span", { class: "tg-time" }, `${formatTime(s)} – ${formatTime(e)}`)));
    }
    if (sameDay(day, today)) {
      col.append(h("div", { class: "now-line", style: { top: `${(minutesOfDay(today) / 60) * HOUR_PX}px` } }));
    }
    return col;
  });

  const body = h("div", { class: "tg-body", style: { height: `${24 * HOUR_PX}px` } }, hours, columns);
  const scroller = h("div", { class: "tg-scroll" }, body);
  root.replaceChildren(h("div", { class: `tg${multi ? "" : " single"}` }, header, allDay, scroller));
  return scroller;
}

/// Scroll a time grid so `minutes` (after midnight) is near the top.
export function scrollToMinutes(root, minutes) {
  const scroller = root.querySelector(".tg-scroll");
  if (scroller) scroller.scrollTop = Math.max(0, (minutes / 60) * HOUR_PX - HOUR_PX);
}
export const scrollPosition = (root) => root.querySelector(".tg-scroll")?.scrollTop;
export function restoreScroll(root, top) {
  const scroller = root.querySelector(".tg-scroll");
  if (scroller) scroller.scrollTop = top;
}
