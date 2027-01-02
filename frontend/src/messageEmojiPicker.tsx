import { useEffect, useRef, useState } from "react";
import { emojiCategories, loadStandardEmoji, searchEmoji, serverCategory, serverEmoji } from "./emojiCatalog";
import type { EmojiChoice, GuildEmoji } from "./emojiCatalog";

const recentCategory = -1;
const tones = ["Default", "Light", "Medium-light", "Medium", "Medium-dark", "Dark"];
let recent: EmojiChoice[] = [];

export function EmojiGlyph({ choice }: { choice: EmojiChoice }) {
  return choice.image
    ? <img className="discord-emoji" src={choice.image} alt="" draggable={false} loading="lazy" />
    : <span aria-hidden="true">{choice.glyph}</span>;
}

export function MessageEmojiPicker({ label, emojis, disabled, selected, compact, onSelect }: {
  label: string;
  emojis: GuildEmoji[];
  disabled?: boolean;
  selected?: string;
  compact?: boolean;
  onSelect: (emoji: string) => void;
}) {
  const [open, setOpen] = useState(false);
  const [unicode, setUnicode] = useState<EmojiChoice[]>();
  const [loadError, setLoadError] = useState(false);
  const [query, setQuery] = useState("");
  const [category, setCategory] = useState(0);
  const [tone, setTone] = useState(0);
  const container = useRef<HTMLDivElement>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  const search = useRef<HTMLInputElement>(null);
  const custom = serverEmoji(emojis);

  useEffect(() => {
    if (!open) return;
    search.current?.focus();
    function dismiss(event: PointerEvent) {
      if (!container.current?.contains(event.target as Node)) setOpen(false);
    }
    document.addEventListener("pointerdown", dismiss);
    return () => document.removeEventListener("pointerdown", dismiss);
  }, [open]);

  useEffect(() => {
    if (!open || unicode) return;
    let active = true;
    void loadStandardEmoji().then(result => { if (active) setUnicode(result); })
      .catch(() => { if (active) setLoadError(true); });
    return () => { active = false; };
  }, [open, unicode]);

  const entries = [...custom, ...unicode ?? []];
  const visibleRecent = recent.filter(item => !item.image || custom.some(choice => choice.value === item.value));
  const groups = [
    ...(visibleRecent.length ? [{ id: recentCategory, name: "Recent" }] : []),
    ...(custom.length ? [{ id: serverCategory, name: "Server" }] : []),
    ...emojiCategories.map((name, id) => ({ id, name })),
  ];
  const currentGroup = groups.some(group => group.id === category) ? category : 0;
  const results = !open ? [] : query.trim() ? searchEmoji(entries, query)
    : currentGroup === recentCategory ? visibleRecent : entries.filter(emoji => emoji.category === currentGroup);
  const selectedChoice = entries.find(choice => choice.value === selected);
  const triggerContents = selectedChoice
    ? compact
      ? <EmojiGlyph choice={selectedChoice} />
      : <span className="message-picker-selected">
        <EmojiGlyph choice={selectedChoice} />
        <span>{selectedChoice.image ? `:${selectedChoice.name}:` : selectedChoice.name}</span>
      </span>
    : selected || (compact ? "☺" : label);

  function choose(choice: EmojiChoice) {
    recent = [choice, ...recent.filter(item => item.name !== choice.name || item.category !== choice.category)].slice(0, 24);
    setOpen(false);
    trigger.current?.focus();
    onSelect(choice.value);
  }

  return <div ref={container} className="message-picker" onKeyDown={event => {
    if (open && event.key === "Escape") {
      event.stopPropagation();
      setOpen(false);
      trigger.current?.focus();
    }
  }}>
    <button ref={trigger} className={compact ? "secondary message-picker-trigger" : "secondary"} type="button" disabled={disabled}
      aria-label={label} title={label} aria-expanded={open} aria-haspopup="dialog"
      onMouseDown={event => event.preventDefault()} onClick={() => {
        setQuery("");
        setLoadError(false);
        setCategory(visibleRecent.length ? recentCategory : custom.length ? serverCategory : 0);
        setOpen(!open);
      }}>{triggerContents}</button>
    {open && !disabled && <div className="field emoji-picker-popover message-picker-popup" role="dialog" aria-label={label}>
      <div className="message-picker-filters">
        <input ref={search} type="search" aria-label="Search emojis" placeholder="Search emojis"
          value={query} onChange={event => setQuery(event.target.value)}
          onKeyDown={event => { if (event.key === "Enter") event.preventDefault(); }} />
        <select aria-label="Emoji skin tone" value={tone} onChange={event => setTone(Number(event.target.value))}>
          {tones.map((name, index) => <option key={name} value={index}>{name}</option>)}
        </select>
      </div>
      {!query.trim() && <div className="message-emoji-categories" aria-label="Emoji categories">
        {groups.map(group => <button key={group.id} type="button" aria-pressed={group.id === currentGroup}
          onClick={() => setCategory(group.id)}>{group.name}</button>)}
      </div>}
      {loadError ? <small role="status">Standard emojis could not be loaded. Reopen the picker to try again.</small>
        : !unicode && results.length === 0 ? <small role="status">Loading emojis…</small>
        : results.length === 0 && <small role="status">No matching emojis.</small>}
      <div className="message-picker-grid">
        {results.map(choice => {
          const glyph = choice.skins?.find(skin => skin.tone === tone)?.emoji ?? choice.glyph;
          const item = choice.image ? choice : { ...choice, glyph, value: glyph };
          const name = choice.image ? `:${choice.name}:` : choice.name;
          return <button key={choice.value} type="button" title={name} aria-label={name}
            onClick={() => choose(item)}><EmojiGlyph choice={item} /></button>;
        })}
      </div>
    </div>}
  </div>;
}
