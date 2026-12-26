import { useState } from 'react';

// Two addresses joined by a comma are two links.
const webLink = /https?:\/\/(?:(?!,https?:\/\/)[^\s<>"])+/g;
/** What makes an address read as another site's: a user name, a backslash, or a character that turns its direction. */
const disguised =
  /^https?:\/+[^/?#]*@|[\\\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]/;
const brackets: Record<string, string> = { ')': '(', ']': '[', '}': '{' };

/** A link as written, without the punctuation of the sentence around it. Reads long text in one pass. */
function trimmed(link: string): string {
  let end = link.length;
  while (`.,;:!?…'’”)]}`.includes(link.charAt(end - 1))) end--;
  // Keep a closing bracket that the address itself opened, as in /wiki/Relay_(device).
  const seen: Record<string, number> = {};
  for (const mark of link.slice(0, end)) seen[mark] = (seen[mark] ?? 0) + 1;
  for (; end < link.length; end++) {
    const mark = link.charAt(end);
    const open = brackets[mark];
    if (!open || (seen[open] ?? 0) <= (seen[mark] ?? 0)) break;
    seen[mark] = (seen[mark] ?? 0) + 1;
  }
  const url = link.slice(0, end);
  return URL.canParse(url) && !disguised.test(url) ? url : '';
}

const blank = /[\s\p{Default_Ignorable_Code_Point}]/u;
/** Text without the blank end that mail senders pad a preview with. Reads long text in one pass. */
function unpadded(text: string): string {
  let end = text.length;
  while (blank.test(text.charAt(end - 1))) end--;
  // An invisible character right after the last visible one belongs to it, as in ❤️.
  const padding = text.slice(end).search(/\s/);
  return padding < 0 ? text : text.slice(0, end + padding);
}

/** Text as the phone or browser sent it, without a blank end and with its web links clickable. */
export function LinkedText({ text: original }: { text: string }) {
  const text = unpadded(original);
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

/** Why a request failed. */
export const reason = (error: unknown) =>
  (error instanceof Error && error.message) ||
  'the connection to the receiver changed. Try again.';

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
