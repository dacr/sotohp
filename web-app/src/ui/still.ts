// Tells when the page stands still : what is only worth doing for what is being looked at waits for it.
let moving = false;
let timer: ReturnType<typeof setTimeout> | undefined;
const waiting = new Set<() => void>();

window.addEventListener(
  "scroll",
  () => {
    moving = true;
    clearTimeout(timer);
    timer = setTimeout(() => {
      moving = false;
      const calls = [...waiting];
      waiting.clear();
      calls.forEach((call) => call());
    }, 160);
  },
  { passive: true, capture: true }
);

/** Calls back at once when nothing moves, at the end of the scroll otherwise ; the function returned gives it up. */
export function whenStill(call: () => void): () => void {
  if (!moving) {
    call();
    return () => {};
  }
  waiting.add(call);
  return () => waiting.delete(call);
}
