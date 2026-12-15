// Reordering a list by dragging an item's handle, with a mouse, a finger or a
// pen (Pointer Events cover all three), or with the keyboard (arrow keys on
// the focused handle). The handle has `touch-action: none` in the CSS, so on
// a phone dragging it moves the item instead of scrolling the page.
//
//   makeSortable(ul, { onMove(ids, movedId), onEnd() })
//
// Items are the <li>s that have a `.handle`, with their id in data-id. onMove
// gets the ids of the movable items in their new order; onEnd is called after
// every drag (also a cancelled one), when the list may be re-rendered again.

let drag = null; // the drag in progress
/// True during a drag: the app must not re-render the list then.
export const dragging = () => drag !== null;

const movable = (list) => [...list.children].filter(isMovable);
const isMovable = (li) => !!li?.querySelector(":scope > .handle");
const ids = (items) => items.map((li) => li.dataset.id);

export function makeSortable(list, { onMove, onEnd }) {
  list.addEventListener("pointerdown", (e) => {
    const handle = e.target.closest(".handle");
    if (!handle || drag || !e.isPrimary || e.button !== 0) return;
    e.preventDefault(); // no text selection
    startDrag(list, handle, e, onMove, onEnd);
  });
  // On the document, so moves and the release still count when the pointer
  // leaves the list (pointer capture normally sends them to the handle, but
  // it isn't guaranteed, e.g. for events dispatched by tests).
  document.addEventListener("pointermove", (e) => drag?.move(e));
  document.addEventListener("pointerup", (e) => drag?.end(e));
  document.addEventListener("pointercancel", (e) => drag?.end(e));
  // Belt and braces for browsers that would still scroll the page. Touch
  // events go to where the touch started, so the list sees them all.
  list.addEventListener("touchmove", (e) => drag && e.cancelable && e.preventDefault(), { passive: false });

  list.addEventListener("keydown", (e) => {
    const handle = e.target.closest(".handle");
    if (!handle || (e.key !== "ArrowUp" && e.key !== "ArrowDown")) return;
    e.preventDefault();
    const items = movable(list);
    const item = handle.closest("li");
    const from = items.indexOf(item);
    const to = from + (e.key === "ArrowUp" ? -1 : 1);
    if (to < 0 || to >= items.length) return;
    const order = ids(items);
    order.splice(to, 0, order.splice(from, 1)[0]);
    onMove(order, item.dataset.id);
  });
}

function startDrag(list, handle, start, onMove, onEnd) {
  const item = handle.closest("li");
  const before = ids(movable(list)).join();
  const grab = start.clientY - item.getBoundingClientRect().top; // where the item was grabbed
  let y = start.clientY;
  // Keep the pointer on the handle (cursor, no hover effects elsewhere). Taken
  // again after each move of the item in the page, in case that released it.
  const capture = () => {
    try {
      if (!handle.hasPointerCapture(start.pointerId)) handle.setPointerCapture(start.pointerId);
    } catch { /* not a real pointer (tests dispatching events), or already released */ }
  };
  capture();
  item.classList.add("dragging");

  const middle = (el) => {
    const r = el.getBoundingClientRect();
    return r.top + r.height / 2;
  };

  // Move the item past a neighbour once the pointer passes the neighbour's
  // middle, then shift it to stay under the pointer.
  function place() {
    let prev = item.previousElementSibling;
    while (isMovable(prev) && y < middle(prev)) {
      prev.before(item);
      prev = item.previousElementSibling;
    }
    let next = item.nextElementSibling;
    while (isMovable(next) && y > middle(next)) {
      next.after(item);
      next = item.nextElementSibling;
    }
    item.style.transform = "";
    item.style.transform = `translateY(${y - grab - item.getBoundingClientRect().top}px)`;
    capture();
  }

  // Near the top or bottom of the screen, scroll (the page can't scroll by
  // itself while a finger drags the handle).
  let frame;
  function autoScroll() {
    const edge = 56;
    const speed = y < edge ? -10 : y > innerHeight - edge ? 10 : 0;
    if (speed) {
      scrollBy(0, speed);
      place();
    }
    frame = requestAnimationFrame(autoScroll);
  }
  frame = requestAnimationFrame(autoScroll);

  drag = {
    move(e) {
      if (e.pointerId !== start.pointerId) return;
      y = e.clientY;
      place();
    },
    end(e) {
      if (e.pointerId !== start.pointerId) return;
      drag = null;
      cancelAnimationFrame(frame);
      item.classList.remove("dragging");
      item.style.transform = "";
      const order = ids(movable(list));
      if (e.type === "pointerup" && order.join() !== before) onMove(order, item.dataset.id);
      onEnd?.(); // after a cancelled drag, the re-render puts the item back
    },
  };
}
