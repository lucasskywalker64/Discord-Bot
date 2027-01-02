import unicodeDataUrl from "emoji-picker-element-data/en/emojibase/data.json?url";

export type GuildEmoji = {
  id: string;
  name: string;
  animated: boolean;
};

export function emojiImageUrl(id: string, animated: boolean): string {
  return `https://cdn.discordapp.com/emojis/${id}.${animated ? "gif" : "webp"}?size=48`;
}

export function formatEmojiTag(emoji: GuildEmoji): string {
  return `<${emoji.animated ? "a" : ""}:${emoji.name}:${emoji.id}>`;
}

type UnicodeEmoji = {
  annotation: string;
  tags: string[];
  shortcodes: string[];
  emoji: string;
  group: number;
  skins?: { emoji: string; tone: number }[];
};

export type EmojiChoice = {
  value: string;
  name: string;
  glyph: string;
  image?: string;
  category: number;
  keywords: string[];
  shortcodes: string[];
  skins?: UnicodeEmoji["skins"];
};

export const emojiCategories = [
  "Smileys", "People", "Components", "Animals", "Food", "Travel", "Activities", "Objects", "Symbols", "Flags",
];
export const serverCategory = emojiCategories.length;
let standardEmoji: Promise<EmojiChoice[]> | undefined;

export function loadStandardEmoji(): Promise<EmojiChoice[]> {
  standardEmoji ??= fetch(unicodeDataUrl).then(async response => {
    if (!response.ok) throw new Error("Emoji data is unavailable");
    const items = await response.json() as UnicodeEmoji[];
    return items.map(({ annotation, tags, shortcodes, emoji, group, skins }) => ({
      value: emoji, name: annotation, glyph: emoji, category: group,
      keywords: [...shortcodes, ...tags, annotation].map(word => word.toLowerCase()), shortcodes, skins,
    }));
  }).catch((error: unknown) => {
    standardEmoji = undefined;
    throw error;
  });
  return standardEmoji;
}

export function serverEmoji(emojis: GuildEmoji[]): EmojiChoice[] {
  return emojis.map(emoji => ({
    value: formatEmojiTag(emoji), name: emoji.name, glyph: `:${emoji.name}:`,
    image: emojiImageUrl(emoji.id, emoji.animated), category: serverCategory,
    keywords: [emoji.name.toLowerCase()], shortcodes: [emoji.name.toLowerCase()],
  }));
}

export function searchEmoji(choices: EmojiChoice[], query: string, limit = choices.length): EmojiChoice[] {
  const term = query.trim().replace(/^:|:$/g, "").toLowerCase();
  if (!term) return choices.slice(0, limit);
  const prefix: EmojiChoice[] = [];
  const contains: EmojiChoice[] = [];
  for (const emoji of choices) {
    if (emoji.keywords.some(word => word.startsWith(term))) prefix.push(emoji);
    else if (emoji.keywords.some(word => word.includes(term))) contains.push(emoji);
  }
  return [...prefix, ...contains].slice(0, limit);
}
