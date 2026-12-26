const codeWord = /\b(?:codes?|passcodes?|otp|pin|verification|one[- ]time)\b/i;
/** Tested word by word: a pattern for the whole word would take seconds on crafted text. */
const link = /\/\/|\w\.\w[\w.-]*\/|@/;
/** A number with everything written against it, and the numbers that go on after a space. */
const number = /\S*\d\S*(?: \d\S*)*/g;
/** The number itself, past a label such as "OTP:" and Google's "G-", and before a sentence that lacks its space. */
const candidate =
  /^["'“‘([]*(?:\p{L}+[:=])?(?:G-)?(\d{4,8}|\d{3,4}[ -]\d{3,4})["'”’)\].,;:!?]*(?:[.!?]\p{Lu}\S*)?$/u;
const yearOrDate =
  /^(?:(?:19|20)\d\d(?:(?:0[1-9]|1[0-2])[0-3]\d)?|(?:[0-3]\d[01]\d|[01]\d[0-3]\d)(?:19|20)\d\d)$/;
const time = /^(?:[01]\d|2[0-3])[0-5]\d$/;
const beforeTime = /\b(?:at|by|from|until|till)\W*$/i;
const currency =
  'GBP|EUR|USD|BGN|CHF|SEK|NOK|DKK|PLN|CZK|HUF|RON|TRY|JPY|CAD|AUD';
/** Words whose number is a reference, also in "order number is". */
const referenceBefore =
  /\b(?:order|ref|reference|invoice|booking|ticket|case|parcel|tracking|customer|policy|flight)\W*(?:(?:no|number|id|is)\W+)*$/i;
/** Words that make the number after them an amount, a phone number or an account. */
const otherBefore = new RegExp(
  `(?:\\p{Sc}\\W*|\\b(?:${currency}|call|contact|phone|tel|telephone|dial|ring|text|sms|mobile|helpline|helpdesk|support|account|card|ending|number)\\W*(?:(?:us|on|at|to|in|no|number|is)\\W+)*|\\b(?:reply|text|sms|send)\\b[^.!?\\d]*\\bto\\W*)$`,
  'iu',
);
/** "Your code to sign in to your account is": the number is the code, whatever else the sentence names. */
const codeIs = /\b(?:code|passcode|otp|pin)\b[^.!?\d]*\bis\W*$/i;
const otherAfter = new RegExp(
  `^\\s*(?:\\p{Sc}|%|(?:${currency}|pounds?|euros?|dollars?|lev|leva|lv|лв|лева|minutes?|mins?|hours?|hrs?|seconds?|days?|miles?|km|kg|points?)(?!\\p{L}))`,
  'iu',
);

/**
 * The digits of the one-time code in `text`, when it clearly has just one. A missing button is better than a wrong
 * code, so anything that may be an amount, a date, a phone number or a reference doesn't count.
 */
export function oneTimeCode(text: string): string | undefined {
  // Codes come in short messages, and long text would be slow to search.
  if (text.length > 1_000 || !codeWord.test(text)) return undefined;
  const plain = text.replace(/\S+/g, (word) => (link.test(word) ? ' ' : word));
  const codes = new Set<string>();
  for (const { 0: match, index } of plain.matchAll(number)) {
    const written = candidate.exec(match)?.[1] ?? '';
    const digits = written.replace(/\D/g, '');
    const before = plain.slice(Math.max(0, index - 100), index);
    const other =
      // A phone number, such as 0800 1111.
      /^0\d{3}\D/.test(written) ||
      yearOrDate.test(digits) ||
      (time.test(digits) && beforeTime.test(before)) ||
      referenceBefore.test(before) ||
      (otherBefore.test(before) && !codeIs.test(before)) ||
      otherAfter.test(plain.slice(index + match.length));
    if (digits && !other) codes.add(digits);
  }
  return codes.size === 1 ? [...codes][0] : undefined;
}
