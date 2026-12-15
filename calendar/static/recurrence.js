// Repeating events: expanding a series' rule into occurrences.
//
// A series is an event with a `repeat` rule (in its encrypted data):
//   { freq: "daily" | "weekly" | "monthly" | "yearly",
//     interval: 2,            // every 2 days/weeks/...
//     days: [1, 3],           // weekly only: weekdays, 0 = Sunday (Date.getDay)
//     until: "2027-06-30",    // optional: last possible date (inclusive)
//     count: 10 }             // optional: number of occurrences
// and `exdates`: dates of occurrences that were deleted or changed ("this
// event"); a changed one is a separate event with `series_id` set.
//
// Everything is computed in the device's local time: a 10:00 event stays at
// 10:00 across summer/winter time changes. An occurrence is identified by its
// (original) local date, so there is at most one per day.

import { addDays, eventRange, parseYmd, startOfDay, startOfWeek, ymd } from "/views.js";

const DAY_MS = 86_400_000;
/// Rule periods looked at, at most: a safety net against looping forever.
const MAX_PERIODS = 100_000;

export const isSeries = (ev) => !!ev.repeat;

/// Whole days from a to b (local dates; rounding absorbs summer/winter time).
export const daysBetween = (a, b) => Math.round((startOfDay(b) - startOfDay(a)) / DAY_MS);

/// Weekdays of a weekly rule, in week order (Monday first).
function weekdays(rule, first) {
  const days = rule.days?.length ? rule.days : [first.getDay()];
  return [...days].sort((a, b) => ((a + 6) % 7) - ((b + 6) % 7));
}

/// The rule's dates in period number `k` (counted in rule units from `first`).
function datesInPeriod(rule, first, k) {
  switch (rule.freq) {
    case "daily":
      return [addDays(first, k)];
    case "weekly": {
      const week = addDays(startOfWeek(first), 7 * k);
      return weekdays(rule, first).map((day) => addDays(week, (day + 6) % 7));
    }
    case "monthly": {
      // Same day of the month; months without it (e.g. the 31st) are skipped.
      const d = new Date(first.getFullYear(), first.getMonth() + k, first.getDate());
      return d.getDate() === first.getDate() ? [d] : [];
    }
    case "yearly": {
      const d = new Date(first.getFullYear() + k, first.getMonth(), first.getDate());
      return d.getMonth() === first.getMonth() ? [d] : []; // 29 Feb: leap years only
    }
    default:
      return [];
  }
}

/// Rule units (days, weeks, ...) from `first` to `day`.
function unitsBetween(freq, first, day) {
  const months = (day.getFullYear() - first.getFullYear()) * 12 + day.getMonth() - first.getMonth();
  return {
    daily: daysBetween(first, day),
    weekly: Math.floor(daysBetween(startOfWeek(first), day) / 7),
    monthly: months,
    yearly: Math.floor(months / 12),
  }[freq] ?? 0;
}

/// The series' dates (local midnight), in order, from its first day on,
/// skipped ones included (they count towards `count`, as in iCalendar).
/// `from`: a hint that dates before it aren't needed.
export function* ruleDates(rule, first, from = first) {
  const interval = Math.max(1, rule.interval || 1);
  const until = rule.until ? parseYmd(rule.until) : null;
  // Without a count, jump straight to the periods near `from`.
  let period = rule.count ? 0 : Math.max(0, Math.floor(unitsBetween(rule.freq, first, from) / interval) - 1);
  let n = 0;
  for (let steps = 0; steps < MAX_PERIODS; steps++, period++) {
    for (const day of datesInPeriod(rule, first, period * interval)) {
      if (day < first) continue;
      if ((until && day > until) || (rule.count && n >= rule.count)) return;
      n++;
      yield day;
    }
  }
}

/// Stored form of a local time: a date for all-day events, else UTC.
export const stored = (date, allDay) => (allDay ? ymd(date) : date.toISOString());

/// The occurrence of `series` on `day`: a copy of the series with that
/// occurrence's times, and `occurrence` set to its date.
function occurrenceOn(series, day) {
  const [s, e] = eventRange(series);
  let start, end;
  if (series.all_day) {
    start = day;
    end = addDays(day, daysBetween(s, e));
  } else {
    // Same wall-clock time; the length in real time.
    start = new Date(day.getFullYear(), day.getMonth(), day.getDate(), s.getHours(), s.getMinutes());
    end = new Date(start.getTime() + (e - s));
  }
  return { ...series, start: stored(start, series.all_day), end: stored(end, series.all_day), occurrence: ymd(day) };
}

/// Occurrences of `series` overlapping [from, to), skipped dates left out.
export function occurrences(series, from, to) {
  const [s, e] = eventRange(series);
  const excluded = new Set(series.exdates ?? []);
  const out = [];
  // Occurrences that started before `from` may still be going on.
  const lookBack = new Date(from.getTime() - (e - s) - DAY_MS);
  for (const day of ruleDates(series.repeat, startOfDay(s), lookBack)) {
    if (day >= to) break;
    if (excluded.has(ymd(day))) continue;
    const occ = occurrenceOn(series, day);
    const [os, oe] = eventRange(occ);
    if (os < to && (oe > from || (+os === +oe && os >= from))) out.push(occ);
  }
  return out;
}

/// All events to show in [from, to): series replaced by their occurrences.
export function expandAll(events, from, to) {
  return events.flatMap((ev) => (isSeries(ev) ? occurrences(ev, from, to) : [ev]));
}

/// The first date of the series (its first occurrence, unless skipped).
export function firstDate(series) {
  return ruleDates(series.repeat, startOfDay(eventRange(series)[0])).next().value ?? null;
}

/// How many of the series' dates come before `day` (skipped ones included).
export function countBefore(series, day) {
  let n = 0;
  for (const d of ruleDates(series.repeat, startOfDay(eventRange(series)[0]))) {
    if (d >= day) break;
    n++;
  }
  return n;
}

// ---- Reminders ----

/// When to remind (unix seconds) for an event starting at `start` (local
/// Date), `reminder` minutes before. All-day events count from 9:00 on their
/// first day. Computed on the device: it knows the time zone.
export function remindAt(allDay, start, reminder) {
  if (reminder == null) return null;
  const base = allDay ? new Date(start.getFullYear(), start.getMonth(), start.getDate(), 9) : start;
  return Math.floor((base.getTime() - reminder * 60_000) / 1000);
}

/// How far ahead devices compute a series' reminders for the server.
export const REMINDER_HORIZON_DAYS = 60;
const MAX_REMINDERS = 150; // the server accepts 200

/// The reminders of the series' occurrences from an hour ago (the server
/// still sends reminders that are up to an hour late) to the horizon:
/// [{remind_at, start, end}], what the server needs to send them.
export function upcomingReminders(series, now = Date.now()) {
  if (series.reminder == null) return [];
  const earliest = Math.floor(now / 1000) - 3600;
  const latest = Math.floor(now / 1000) + REMINDER_HORIZON_DAYS * 86_400;
  // Reminders come up to `reminder` minutes before the occurrence (all-day
  // ones: from 9:00 that day): look at a wider range, then filter exactly.
  const margin = (series.reminder + 24 * 60) * 60_000;
  const from = new Date(earliest * 1000 - DAY_MS);
  const to = new Date(latest * 1000 + margin);
  return occurrences(series, from, to)
    .map((occ) => ({ remind_at: remindAt(occ.all_day, eventRange(occ)[0], occ.reminder), start: occ.start, end: occ.end }))
    .filter((r) => r.remind_at >= earliest && r.remind_at <= latest)
    .slice(0, MAX_REMINDERS);
}
