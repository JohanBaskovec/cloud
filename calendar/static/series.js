// Saving events from the editor, and changing or deleting occurrences of
// repeating events: "this event", "this and following events", "all events".
// Pure functions: they return the events to save (store.saveEvents), so a
// series and the events split from it are saved (and synced) together.
//
// A draft is what the editor form says:
//   {title, notes, all_day, start, end, reminder, repeat}
// An occurrence is a copy of its series with the occurrence's times and
// `occurrence` (its date), see recurrence.js.

import { addDays, eventRange, parseYmd, startOfDay, ymd } from "/views.js";
import { countBefore, daysBetween, firstDate, isSeries, remindAt, stored } from "/recurrence.js";

export { isSeries };

/// Whether two repeat rules are the same (null: doesn't repeat).
export const sameRule = (a, b) => ruleKey(a) === ruleKey(b);
function ruleKey(r) {
  if (!r) return "none";
  const days = r.freq === "weekly" ? [...(r.days ?? [])].sort() : [];
  return JSON.stringify([r.freq, r.interval || 1, days, r.until ?? null, r.count ?? null]);
}

/// The event `base` (or a new one: {id}) with the draft applied.
export function fromDraft(base, draft) {
  const { occurrence, ...rest } = base; // never save an occurrence as such
  const ev = { ...rest, ...draft, deleted: false };
  if (draft.repeat) {
    ev.remind_at = null; // a series' reminders go to the server as a schedule
    ev.exdates = rest.exdates ?? [];
  } else {
    ev.remind_at = remindAt(draft.all_day, eventRange(draft)[0], draft.reminder);
    delete ev.exdates;
  }
  return ev;
}

const deleted = (ev) => ({ ...ev, deleted: true });
const shiftDates = (dates, days) => (days ? dates.map((d) => ymd(addDays(parseYmd(d), days))) : dates);
const startsOnOrAfter = (ev, date) => ymd(eventRange(ev)[0]) >= date;

/// Skip the occurrence on `date` (it was deleted, or replaced by its own event).
const withoutDate = (series, date) => ({ ...series, exdates: [...new Set([...(series.exdates ?? []), date])] });

/// The series cut short: its last occurrence is the one before `date`.
function endBefore(series, date) {
  const { count, ...repeat } = series.repeat;
  return {
    ...series,
    repeat: { ...repeat, until: ymd(addDays(parseYmd(date), -1)) },
    exdates: (series.exdates ?? []).filter((d) => d < date),
  };
}

const isFirst = (series, occ) => ymd(firstDate(series) ?? new Date(0)) === occ.occurrence;

// ---- Changing ----

/// "This event": the occurrence becomes an event of its own, linked to the
/// series (so deleting the series deletes it), and the series skips that date.
export function editThis(series, occ, draft) {
  return [
    withoutDate(series, occ.occurrence),
    fromDraft({ id: crypto.randomUUID(), series_id: series.id }, { ...draft, repeat: null }),
  ];
}

/// "All events": the change applies to the series. A changed time or date
/// moves every occurrence the same way. Changed occurrences stay as they are.
export function editAll(series, occ, draft) {
  if (!draft.repeat) return [fromDraft(series, draft)]; // no longer repeats: just this event
  const days = daysBetween(eventRange(occ)[0], eventRange(draft)[0]);
  return [fromDraft(
    { ...series, exdates: shiftDates(series.exdates ?? [], days) },
    { ...draft, ...movedBy(series, draft, days), repeat: shiftWeekdays(draft.repeat, series.repeat, days) },
  )];
}

/// Moving a weekly event's day moves its weekdays too (Mon+Wed, moved a day
/// later: Tue+Thu), unless they were changed in the form as well.
function shiftWeekdays(rule, oldRule, days) {
  if (rule.freq !== "weekly" || oldRule.freq !== "weekly" || !(days % 7)) return rule;
  if ([...rule.days].sort().join() !== [...(oldRule.days ?? [])].sort().join()) return rule;
  return { ...rule, days: rule.days.map((d) => (((d + days) % 7) + 7) % 7) };
}

/// The series' first start and end, moved by `days`, at the draft's time of
/// day and with the draft's length.
function movedBy(series, draft, days) {
  const allDay = draft.all_day;
  const [newStart, newEnd] = eventRange(draft);
  const day = addDays(startOfDay(eventRange(series)[0]), days);
  const start = allDay ? day : new Date(day.getFullYear(), day.getMonth(), day.getDate(), newStart.getHours(), newStart.getMinutes());
  const end = allDay ? addDays(day, daysBetween(newStart, newEnd)) : new Date(start.getTime() + (newEnd - newStart));
  return { start: stored(start, allDay), end: stored(end, allDay) };
}

/// "This and following": the series ends before this occurrence, and a new
/// series (with the change) starts with it. The later skipped dates and
/// changed occurrences move to the new series.
export function editFollowing(series, occ, draft, overrides) {
  if (isFirst(series, occ)) return editAll(series, occ, draft);
  const head = endBefore(series, occ.occurrence);
  if (!draft.repeat) return [head, fromDraft({ id: crypto.randomUUID() }, draft)];

  const days = daysBetween(eventRange(occ)[0], eventRange(draft)[0]);
  let repeat = shiftWeekdays(draft.repeat, series.repeat, days);
  if (repeat.count && repeat.count === series.repeat.count) {
    // "After 10 times" still means 10 in all, not 10 more.
    repeat = { ...repeat, count: Math.max(1, repeat.count - countBefore(series, parseYmd(occ.occurrence))) };
  }
  const later = (series.exdates ?? []).filter((d) => d >= occ.occurrence);
  const tail = fromDraft({ id: crypto.randomUUID(), exdates: shiftDates(later, days) }, { ...draft, repeat });
  const moved = overrides.filter((o) => startsOnOrAfter(o, occ.occurrence)).map((o) => ({ ...o, series_id: tail.id }));
  return [head, tail, ...moved];
}

// ---- Deleting ----

export const deleteThis = (series, occ) => [withoutDate(series, occ.occurrence)];

/// The series and its changed occurrences.
export const deleteAll = (series, overrides) => [deleted(series), ...overrides.map(deleted)];

export function deleteFollowing(series, occ, overrides) {
  if (isFirst(series, occ)) return deleteAll(series, overrides);
  return [
    endBefore(series, occ.occurrence),
    ...overrides.filter((o) => startsOnOrAfter(o, occ.occurrence)).map(deleted),
  ];
}
