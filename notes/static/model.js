// What a note contains, and the rules for tags, search, order and merging.
// No storage, network or page here: store.js and app.js use these.
//
// The encrypted part of a note is {body, pinned, tags}. Notes saved before
// pins and tags existed only have {body}: the missing fields get defaults.

export const MAX_TAG_LENGTH = 40;

/// The encrypted fields of a note, with defaults for missing ones.
export function content(note) {
  return {
    body: typeof note?.body === "string" ? note.body : "",
    pinned: note?.pinned === true,
    tags: uniqueTags(Array.isArray(note?.tags) ? note.tags : []),
  };
}

export const isEmpty = (note) => !note.body.trim() && note.tags.length === 0;

export function sameContent(a, b) {
  const x = content(a);
  const y = content(b);
  return x.body === y.body && x.pinned === y.pinned && sameTags(x.tags, y.tags);
}

// ---- Tags ----
// Kept as typed, but compared without case: "Work" and "work" are one tag.

/// "  #Road trip " → "Road-trip"; "" if nothing is left.
export function normalizeTag(text) {
  return String(text).trim().replace(/^#+/, "").replace(/[\s,]+/g, "-").slice(0, MAX_TAG_LENGTH);
}

const tagKey = (tag) => tag.toLowerCase();

export const hasTag = (tags, tag) => tags.some((t) => tagKey(t) === tagKey(tag));

export function uniqueTags(tags) {
  const out = [];
  for (const tag of tags.map(normalizeTag)) if (tag && !hasTag(out, tag)) out.push(tag);
  return out;
}

const sameTags = (a, b) => a.length === b.length && a.every((t) => hasTag(b, t));

/// Every tag used in `notes`, once, sorted alphabetically.
export function allTags(notes) {
  return uniqueTags(notes.flatMap((n) => n.tags ?? [])).sort((a, b) => a.localeCompare(b, undefined, { sensitivity: "base" }));
}

// ---- List: search and order ----

/// Every word of the query must appear in the text or in a tag; a word
/// starting with # only matches tags (by their beginning: #wo finds #work).
export function matches(note, query) {
  const words = query.toLowerCase().split(/\s+/).filter(Boolean);
  const body = note.body.toLowerCase();
  const tags = note.tags.map(tagKey);
  return words.every((word) =>
    word.startsWith("#")
      ? tags.some((t) => t.startsWith(word.slice(1)))
      : body.includes(word) || tags.some((t) => t.includes(word)));
}

/// Pinned notes first, then the most recently changed.
export function byPinnedThenRecent(a, b) {
  return (b.pinned === true) - (a.pinned === true) || b.updated_at.localeCompare(a.updated_at);
}

// ---- Merging edits made on two devices ----

/// Three-way merge of a note changed on this device (`mine`) and on another
/// one (`theirs`), both starting from `base` (null if unknown). Pin and tags
/// always merge (a tag added on one device and another removed on the other
/// both count); the text merges only if one side left it unchanged.
/// Returns the merged content, or null if both sides changed the text.
export function mergeEdits(base, mine, theirs) {
  [base, mine, theirs] = [base && content(base), content(mine), content(theirs)];
  let body = theirs.body;
  if (mine.body !== theirs.body && (!base || mine.body !== base.body)) {
    if (base && theirs.body === base.body) body = mine.body;
    else return null;
  }
  const pinned = base && mine.pinned === base.pinned ? theirs.pinned : mine.pinned;
  const baseTags = base?.tags ?? [];
  const added = mine.tags.filter((t) => !hasTag(baseTags, t));
  const removed = baseTags.filter((t) => !hasTag(mine.tags, t));
  const tags = uniqueTags([...theirs.tags, ...added]).filter((t) => !hasTag(removed, t));
  return { body, pinned, tags };
}
