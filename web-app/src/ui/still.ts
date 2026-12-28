// Tells when the page stands still : what is only worth doing for what is being looked at waits for it.
let moving = false;
let timer: ReturnType<typeof setTimeout> | undefined;
const waiting = new Set<() => void>();
let frame = 0;

function callAll() {
  frame = 0;
  if (moving) return;
  const calls = [...waiting];
  waiting.clear();
  calls.forEach((call) => call());
}

window.addEventListener(
  "scroll",
  () => {
    moving = true;
    clearTimeout(timer);
    timer = setTimeout(() => {
      moving = false;
      callAll();
    }, 160);
  },
  { passive: true, capture: true }
);

/**
 * Calls back at the next frame when nothing moves, at the end of the scroll otherwise ; the function returned gives it
 * up. All together : dozens of photos coming one after the other, each changing as soon as it is there, are an endless
 * chain of updates to React, which gives up after 50 of them.
 */
export function whenStill(call: () => void): () => void {
  waiting.add(call);
  if (!moving && !frame) frame = requestAnimationFrame(callAll);
  return () => waiting.delete(call);
}
