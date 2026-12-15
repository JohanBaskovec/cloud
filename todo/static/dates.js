// Due dates and reminder times. A due date is a local calendar day
// ("2026-12-14") with an optional local time ("14:30"): "due Monday" stays
// Monday wherever the phone is. Only the reminder time is turned into an
// absolute instant (unix seconds), because the server must know when to send it.

const pad = (n) => String(n).padStart(2, "0");
export const ymd = (d) => `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
export const hhmm = (d) => `${pad(d.getHours())}:${pad(d.getMinutes())}`;

export function parseYmd(s) {
  const [y, m, d] = s.split("-").map(Number);
  return new Date(y, m - 1, d);
}

export function addDays(d, n) {
  const r = new Date(d); // setDate keeps the clock time across summer/winter time changes
  r.setDate(r.getDate() + n);
  return r;
}

/// Reminder choices: minutes before the due time.
export const REMINDERS = [
  ["", "No reminder"], [0, "At due time"], [15, "15 minutes before"], [60, "1 hour before"],
  [1440, "1 day before"], [10080, "1 week before"],
];

/// Todos due on a day without a time count from this hour for reminders.
const DAY_REMINDER_HOUR = 9;

/// The moment a todo is due: its time, or the end of its day without one
/// (it's only overdue once the day is over).
function dueMoment(todo) {
  const day = parseYmd(todo.due);
  if (!todo.due_time) return addDays(day, 1);
  const [h, m] = todo.due_time.split(":").map(Number);
  day.setHours(h, m);
  return day;
}

/// When to notify (unix seconds), or null. `previous` is the todo's stored
/// remind_at: a reminder time already in the past is only kept if it didn't
/// change (e.g. renaming a todo whose reminder was sent), so setting a
/// reminder for a moment that has passed doesn't notify at once.
export function remindAt(todo, previous = null, now = new Date()) {
  if (todo.done || !todo.due || todo.reminder == null) return null;
  const base = parseYmd(todo.due);
  if (todo.due_time) {
    const [h, m] = todo.due_time.split(":").map(Number);
    base.setHours(h, m);
  } else {
    base.setHours(DAY_REMINDER_HOUR);
  }
  const at = Math.floor((base.getTime() - todo.reminder * 60_000) / 1000);
  return at * 1000 >= now.getTime() || at === previous ? at : null;
}

const fmt = (opts) => new Intl.DateTimeFormat(undefined, opts);
const fmtWeekday = fmt({ weekday: "short" });
const fmtDay = fmt({ weekday: "short", day: "numeric", month: "short" });
const fmtDayYear = fmt({ day: "numeric", month: "short", year: "numeric" });
const fmtTime = fmt({ hour: "numeric", minute: "2-digit" });

/// The due day in words: "Today", "Tomorrow", "Fri", "Mon 4 Jan"...
export function dayName(due, now = new Date()) {
  const day = parseYmd(due);
  const days = Math.round((day - parseYmd(ymd(now))) / 86_400_000);
  if (days === 0) return "Today";
  if (days === 1) return "Tomorrow";
  if (days === -1) return "Yesterday";
  if (days > 1 && days < 7) return fmtWeekday.format(day);
  return day.getFullYear() === now.getFullYear() ? fmtDay.format(day) : fmtDayYear.format(day);
}

export function timeName(time) {
  const [h, m] = time.split(":").map(Number);
  return fmtTime.format(new Date(2000, 0, 1, h, m));
}

/// What the todo list shows: { text, state } with state "overdue", "today"
/// or "later" (for the colour), or null without a due date.
export function dueLabel(todo, now = new Date()) {
  if (!todo.due) return null;
  const when = dayName(todo.due, now) + (todo.due_time ? ` ${timeName(todo.due_time)}` : "");
  if (!todo.done && dueMoment(todo) <= now) return { text: `Overdue · ${when}`, state: "overdue" };
  return { text: when, state: todo.due === ymd(now) ? "today" : "later" };
}

/// Sort key: by day, then time; todos without a time first on their day.
export const dueKey = (todo) => (todo.due ? `${todo.due}T${todo.due_time ?? "00:00"}` : null);
