type Response = {
  readonly destroyed: boolean;
  readonly writableFinished: boolean;
  destroy(): void;
  once(event: 'close' | 'finish', listener: () => void): void;
  off(event: 'close' | 'finish', listener: () => void): void;
};

/** A large request holds one slot until its work and its response are both done. */
export function largeBodySlots(capacity: number) {
  let free = capacity;
  const waiting = new Set<() => void>();
  function release() {
    free++;
    waiting.values().next().value?.();
  }
  return (response: Response) =>
    new Promise<(() => void) | undefined>((resolve) => {
      function cancel() {
        waiting.delete(admit);
        resolve(undefined);
      }
      function admit() {
        waiting.delete(admit);
        response.off('close', cancel);
        free--;
        resolve(() => {
          if (response.destroyed || response.writableFinished) return release();
          // The handler has finished. Node's request timeout does not bound
          // how long its response can still be waiting to flush.
          const deadline = setTimeout(() => response.destroy(), 15_000);
          function finished() {
            clearTimeout(deadline);
            response.off('close', finished);
            response.off('finish', finished);
            release();
          }
          response.once('close', finished);
          response.once('finish', finished);
        });
      }
      if (response.destroyed) cancel();
      else if (free) admit();
      else {
        waiting.add(admit);
        response.once('close', cancel);
      }
    });
}
