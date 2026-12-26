/**
 * Pure speech text cleaners shared between server and client.
 */

export function cleanSttOutput(raw: string): string {
  const trimmed = raw
    .replace(/\[(?:BLANK_AUDIO|MUSIC|SILENCE|APPLAUSE|LAUGHTER|NOISE|INAUDIBLE)\]/gi, "")
    .replace(/\((?:music|silence|applause|laughter|background noise|inaudible|typing)\)/gi, "")
    .replace(/<\|[^|]+?\|>/g, "")
    .replace(/\s+/g, " ")
    .trim();
  if (!trimmed || !/[\p{L}\p{N}]/u.test(trimmed)) return "";
  return trimmed;
}

/** Strips Markdown syntax and bounds length so TTS reads naturally in earbuds. */
export function toSpokenText(markdown: string, maxChars = 900): string {
  const plain = markdown
    .replace(/```[\s\S]*?(```|$)/g, " ")
    .replace(/`([^`\n]+)`/g, "$1")
    .replace(/!\[[^\]]*\]\([^)]*\)/g, "")
    .replace(/\[([^\]]+)\]\([^)]*\)/g, "$1")
    .replace(/https?:\/\/\S+/g, "")
    .replace(/<\/?[a-z][^>]*>/gi, "")
    .replace(/^\s{0,3}#{1,6}\s*/gm, "")
    .replace(/^\s*(?:>\s?)+/gm, "")
    .replace(/^\s*(?:[-*+]|\d+[.)])\s+/gm, "")
    .replace(/^\s*(?:\|\s*:?-+:?\s*)+\|?\s*$/gm, "")
    .replace(/[ \t]*\|[ \t]*/g, ", ")
    .replace(/\s*(?:->|=>|[→⇒])\s*/g, " to ")
    .replace(/\p{Extended_Pictographic}️?/gu, "")
    .replace(/(\*\*|__|~~)(?=\S)([\s\S]*?\S)\1/g, "$2")
    .replace(/(?<![\p{L}\p{N}])[*_](?=\S)|(?<=\S)[*_](?![\p{L}\p{N}])/gu, "")
    .replace(/\s+/g, " ")
    .trim();

  if (plain.length <= maxChars) return plain;
  const slice = plain.slice(0, maxChars);
  const lastStop = Math.max(slice.lastIndexOf(". "), slice.lastIndexOf("! "), slice.lastIndexOf("? "));
  return (lastStop > maxChars * 0.45 ? slice.slice(0, lastStop + 1) : slice.trim()) + "";
}

const ITALIAN_WORDS = new Set([
  "che", "non", "sono", "come", "stanno", "gli", "agenti", "agente", "batteria",
  "passi", "oggi", "ciao", "grazie", "dimmi", "puoi", "per", "con", "nella",
  "della", "delle", "degli", "dello", "tutto", "bene", "fatto", "finito", "attivo",
  "attivi", "questo", "questa", "questi", "ecco", "allora", "adesso", "ora",
  "quanti", "quanto", "qual", "quale", "dove", "quando", "perche", "perché",
  "anche", "molto", "ancora", "sempre", "niente", "nessuno", "nessun", "mio",
  "mia", "tuo", "tua", "suo", "sua", "stato", "sta", "stai", "ho", "hai", "ha",
  "abbiamo", "hanno", "sei", "siamo", "essere", "fare", "vai", "fammi", "apri",
  "chiudi", "controlla", "controllo", "invia", "manda", "anello", "battito",
  "cuore", "sonno", "temperatura", "ossigeno", "al", "momento", "nessuna",
]);

const ENGLISH_WORDS = new Set([
  "the", "and", "are", "you", "your", "how", "what", "where", "when", "why",
  "with", "from", "that", "this", "have", "has", "been", "working", "running",
  "idle", "agent", "agents", "battery", "steps", "today", "right", "now",
  "currently", "check", "tell", "please", "thanks", "thank", "yes", "not",
  "there", "here", "doing", "heart", "rate", "sleep", "ring", "status",
]);

/** Fast zero-dependency Italian vs English detector for TTS voice selection. */
export function detectSpokenLanguage(text: string, fallback: "it" | "en" = "en"): "it" | "en" {
  const clean = text.toLowerCase();
  if (!clean.trim()) return fallback;
  let itScore = (clean.match(/[àèéìòù]/g)?.length ?? 0) * 2;
  let enScore = 0;
  const words = clean.match(/\p{L}+/gu) ?? [];
  for (const w of words) {
    if (ITALIAN_WORDS.has(w)) itScore += 1;
    if (ENGLISH_WORDS.has(w)) enScore += 1;
  }
  if (itScore > enScore && itScore >= 1) return "it";
  if (enScore > itScore) return "en";
  return fallback;
}
