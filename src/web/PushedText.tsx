import { useState } from 'react';

const webLink = /https?:\/\/[^\s<>"]+/g;

/** A link as written, without the punctuation of the sentence around it. */
function trimmed(link: string): string {
  const url = link.replace(/[.,;:!?'\])}]+$/, (end) => {
    // Keep a closing bracket that the address itself opened, as in /wiki/Relay_(device).
    let kept = '';
    for (const mark of end) {
      const open = { ')': '(', ']': '[', '}': '{' }[mark];
      const before = link.slice(0, link.length - end.length) + kept;
      if (!open || before.split(open).length <= before.split(mark).length)
        break;
      kept += mark;
    }
    return kept;
  });
  return URL.canParse(url) ? url : '';
}

/** Text exactly as the phone or browser sent it, with its web links clickable. */
export function LinkedText({ text }: { text: string }) {
  const parts = [];
  let end = 0;
  for (const { 0: match, index } of text.matchAll(webLink)) {
    const url = trimmed(match);
    if (!url) continue;
    parts.push(
      text.slice(end, index),
      <a key={index} href={url} target="_blank" rel="noopener noreferrer">
        {url}
      </a>,
    );
    end = index + url.length;
  }
  return [...parts, text.slice(end)];
}

/** Copies text; `copied` holds for two seconds, and `error` is the browser's refusal. */
export function useCopy(text: string) {
  const [copied, setCopied] = useState(false);
  const [error, setError] = useState('');
  return {
    text,
    copied,
    error,
    async copy() {
      setError('');
      try {
        await navigator.clipboard.writeText(text);
        setCopied(true);
        setTimeout(() => setCopied(false), 2_000);
      } catch (reason) {
        setError(reason instanceof Error ? reason.message : String(reason));
      }
    },
  };
}
