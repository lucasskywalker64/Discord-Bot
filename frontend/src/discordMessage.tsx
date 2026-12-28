import { useEffect, useId, useMemo, useRef, useState } from "react";
import type { KeyboardEvent, ReactNode } from "react";

export type GuildEmoji = {
  id: string;
  name: string;
  animated: boolean;
};

const CUSTOM_EMOJI_PATTERN = /<(a?):([A-Za-z0-9_]{1,64}):(\d{15,25})>/g;
const ACTIVE_SHORTCODE_PATTERN = /(^|\s):([A-Za-z0-9_]{1,32})$/;
const MAX_AUTOCOMPLETE_ITEMS = 8;

export function emojiImageUrl(id: string, animated: boolean): string {
  return `https://cdn.discordapp.com/emojis/${id}.${animated ? "gif" : "webp"}?size=48`;
}

export function formatEmojiTag(emoji: GuildEmoji): string {
  return `<${emoji.animated ? "a" : ""}:${emoji.name}:${emoji.id}>`;
}

function hasCustomEmojiTag(text: string): boolean {
  CUSTOM_EMOJI_PATTERN.lastIndex = 0;
  return CUSTOM_EMOJI_PATTERN.test(text);
}

export function DiscordMessagePreview({ text, className }: { text: string; className?: string }) {
  const nodes: ReactNode[] = [];
  CUSTOM_EMOJI_PATTERN.lastIndex = 0;
  let lastIndex = 0;
  let match: RegExpExecArray | null;
  let key = 0;

  while ((match = CUSTOM_EMOJI_PATTERN.exec(text)) !== null) {
    if (match.index > lastIndex) {
      nodes.push(text.slice(lastIndex, match.index));
    }
    const animated = match[1] === "a";
    const name = match[2];
    const id = match[3];
    nodes.push(
      <img
        key={key++}
        className="discord-emoji"
        src={emojiImageUrl(id, animated)}
        alt={`:${name}:`}
        title={`:${name}:`}
        loading="lazy"
      />
    );
    lastIndex = match.index + match[0].length;
  }

  if (lastIndex < text.length) {
    nodes.push(text.slice(lastIndex));
  }

  return <p className={className ? `discord-message-text ${className}` : "discord-message-text"}>{nodes}</p>;
}

type ShortcodeMatch = {
  start: number;
  end: number;
  query: string;
};

function findActiveShortcode(value: string, caret: number): ShortcodeMatch | null {
  const before = value.slice(0, caret);
  const match = ACTIVE_SHORTCODE_PATTERN.exec(before);
  if (!match) return null;
  const colonIndex = caret - match[2].length - 1;
  return { start: colonIndex, end: caret, query: match[2] };
}

function rankEmojis(emojis: GuildEmoji[], query: string, limit: number): GuildEmoji[] {
  const q = query.trim().toLowerCase();
  if (!q) return emojis.slice(0, limit);
  const prefix: GuildEmoji[] = [];
  const contains: GuildEmoji[] = [];
  for (const emoji of emojis) {
    const lower = emoji.name.toLowerCase();
    if (lower.startsWith(q)) {
      prefix.push(emoji);
    } else if (lower.includes(q)) {
      contains.push(emoji);
    }
  }
  return [...prefix, ...contains].slice(0, limit);
}

export function DiscordMessageInput({
  id,
  name,
  label,
  required,
  rows = 3,
  maxLength,
  placeholder,
  disabled,
  value,
  onChange,
  emojis,
}: {
  id: string;
  name?: string;
  label: ReactNode;
  required?: boolean;
  rows?: number;
  maxLength: number;
  placeholder?: string;
  disabled?: boolean;
  value: string;
  onChange: (next: string) => void;
  emojis: GuildEmoji[];
}) {
  const textareaRef = useRef<HTMLTextAreaElement>(null);
  const containerRef = useRef<HTMLDivElement>(null);
  const searchRef = useRef<HTMLInputElement>(null);
  const listboxId = useId();

  const [pickerOpen, setPickerOpen] = useState(false);
  const [pickerQuery, setPickerQuery] = useState("");
  const [shortcode, setShortcode] = useState<ShortcodeMatch | null>(null);
  const [activeIndex, setActiveIndex] = useState(0);

  const autocompleteMatches = useMemo(() => {
    if (!shortcode || emojis.length === 0) return [];
    return rankEmojis(emojis, shortcode.query, MAX_AUTOCOMPLETE_ITEMS);
  }, [emojis, shortcode]);

  const pickerMatches = useMemo(() => {
    if (!pickerOpen || emojis.length === 0) return [];
    return rankEmojis(emojis, pickerQuery, emojis.length);
  }, [emojis, pickerOpen, pickerQuery]);

  useEffect(() => {
    if (!pickerOpen) return;
    searchRef.current?.focus();
    function handleOutside(event: MouseEvent) {
      if (containerRef.current && !containerRef.current.contains(event.target as Node)) {
        setPickerOpen(false);
      }
    }
    function handleKey(event: globalThis.KeyboardEvent) {
      if (event.key === "Escape") {
        setPickerOpen(false);
        textareaRef.current?.focus();
      }
    }
    document.addEventListener("mousedown", handleOutside);
    document.addEventListener("keydown", handleKey);
    return () => {
      document.removeEventListener("mousedown", handleOutside);
      document.removeEventListener("keydown", handleKey);
    };
  }, [pickerOpen]);

  useEffect(() => {
    setActiveIndex(0);
  }, [shortcode?.query]);

  function refreshShortcode(nextValue: string, caret: number | null) {
    if (disabled || emojis.length === 0 || caret === null) {
      setShortcode(null);
      return;
    }
    setShortcode(findActiveShortcode(nextValue, caret));
  }

  function insertRange(start: number, end: number, insertion: string) {
    const next = value.slice(0, start) + insertion + value.slice(end);
    if (next.length > maxLength) return;
    onChange(next);
    setShortcode(null);
    const nextCaret = start + insertion.length;
    requestAnimationFrame(() => {
      const el = textareaRef.current;
      if (!el) return;
      el.focus();
      el.setSelectionRange(nextCaret, nextCaret);
    });
  }

  function insertEmojiAtCaret(emoji: GuildEmoji) {
    const el = textareaRef.current;
    const start = el ? el.selectionStart : value.length;
    const end = el ? el.selectionEnd : value.length;
    insertRange(start, end, formatEmojiTag(emoji));
    setPickerOpen(false);
    setPickerQuery("");
  }

  function applyAutocomplete(emoji: GuildEmoji) {
    if (!shortcode) return;
    insertRange(shortcode.start, shortcode.end, formatEmojiTag(emoji));
  }

  function handleKeyDown(event: KeyboardEvent<HTMLTextAreaElement>) {
    if (autocompleteMatches.length === 0) return;
    if (event.key === "ArrowDown") {
      event.preventDefault();
      setActiveIndex(i => (i + 1) % autocompleteMatches.length);
    } else if (event.key === "ArrowUp") {
      event.preventDefault();
      setActiveIndex(i => (i - 1 + autocompleteMatches.length) % autocompleteMatches.length);
    } else if (event.key === "Enter" || event.key === "Tab") {
      event.preventDefault();
      const chosen = autocompleteMatches[activeIndex] ?? autocompleteMatches[0];
      if (chosen) applyAutocomplete(chosen);
    } else if (event.key === "Escape") {
      event.preventDefault();
      setShortcode(null);
    }
  }

  const showAutocomplete = !disabled && autocompleteMatches.length > 0;
  const showPreview = hasCustomEmojiTag(value);

  return (
    <div className="field discord-message-field" ref={containerRef}>
      <label htmlFor={id}>{label}</label>

      <div className="discord-message-input-wrap">
        <div className="discord-message-textarea-wrap">
          <textarea
            ref={textareaRef}
            id={id}
            name={name}
            rows={rows}
            maxLength={maxLength}
            required={required}
            disabled={disabled}
            placeholder={placeholder}
            value={value}
            className={emojis.length > 0 ? "has-emoji-button" : undefined}
            aria-autocomplete={emojis.length > 0 ? "list" : undefined}
            aria-controls={showAutocomplete ? listboxId : undefined}
            aria-expanded={showAutocomplete ? true : undefined}
            onChange={event => {
              const nextValue = event.currentTarget.value;
              onChange(nextValue);
              refreshShortcode(nextValue, event.currentTarget.selectionStart);
            }}
            onKeyUp={event => {
              if (event.key === "ArrowDown" || event.key === "ArrowUp" || event.key === "Escape") return;
              refreshShortcode(event.currentTarget.value, event.currentTarget.selectionStart);
            }}
            onClick={event => refreshShortcode(event.currentTarget.value, event.currentTarget.selectionStart)}
            onKeyDown={handleKeyDown}
            onBlur={() => setShortcode(null)}
          />

          {emojis.length > 0 && (
            <button
              type="button"
              className={pickerOpen ? "emoji-picker-icon-btn active" : "emoji-picker-icon-btn"}
              disabled={disabled}
              aria-label="Add server emoji"
              title="Add server emoji"
              aria-expanded={pickerOpen}
              onClick={() => {
                setPickerOpen(open => !open);
                setPickerQuery("");
                setShortcode(null);
              }}
            >
              <svg viewBox="0 0 24 24" width="18" height="18" aria-hidden="true" fill="none"
                stroke="currentColor" strokeWidth="1.9" strokeLinecap="round" strokeLinejoin="round">
                <circle cx="12" cy="12" r="9.5" />
                <circle cx="9" cy="10" r="1" fill="currentColor" stroke="none" />
                <circle cx="15" cy="10" r="1" fill="currentColor" stroke="none" />
                <path d="M8.5 14.5c.9 1.3 2.1 2 3.5 2s2.6-.7 3.5-2" />
              </svg>
            </button>
          )}
        </div>

        {showAutocomplete && (
          <div id={listboxId} role="listbox" aria-label="Server emoji suggestions" className="emoji-autocomplete">
            {autocompleteMatches.map((emoji, index) => (
              <button
                key={emoji.id}
                type="button"
                role="option"
                aria-selected={index === activeIndex}
                className={index === activeIndex ? "emoji-autocomplete-item active" : "emoji-autocomplete-item"}
                onMouseDown={event => {
                  event.preventDefault();
                  applyAutocomplete(emoji);
                }}
              >
                <img
                  className="discord-emoji"
                  src={emojiImageUrl(emoji.id, emoji.animated)}
                  alt=""
                  aria-hidden="true"
                />
                <span>:{emoji.name}:</span>
              </button>
            ))}
          </div>
        )}

        {pickerOpen && !disabled && (
          <div className="emoji-picker-popover" role="dialog" aria-label="Server emoji picker">
            <input
              ref={searchRef}
              type="search"
              className="emoji-picker-search"
              placeholder="Search server emojis…"
              aria-label="Search server emojis"
              value={pickerQuery}
              onChange={event => setPickerQuery(event.currentTarget.value)}
            />
            {pickerMatches.length === 0 ? (
              <p className="muted emoji-picker-empty">No matching server emojis.</p>
            ) : (
              <div className="emoji-picker-grid">
                {pickerMatches.map(emoji => (
                  <button
                    key={emoji.id}
                    type="button"
                    className="emoji-picker-item"
                    title={`:${emoji.name}:`}
                    aria-label={`Insert :${emoji.name}:`}
                    onClick={() => insertEmojiAtCaret(emoji)}
                  >
                    <img
                      className="discord-emoji"
                      src={emojiImageUrl(emoji.id, emoji.animated)}
                      alt={`:${emoji.name}:`}
                      loading="lazy"
                    />
                    <span>:{emoji.name}:</span>
                  </button>
                ))}
              </div>
            )}
          </div>
        )}
      </div>

      {emojis.length > 0 && (
        <span className="discord-message-hint">
          Tip: type <code>:emoji_name</code> or click the smiley icon to insert server emojis.
        </span>
      )}

      {showPreview && (
        <div className="discord-message-preview" aria-label="Message preview">
          <span className="discord-message-preview-label">Preview</span>
          <DiscordMessagePreview text={value} />
        </div>
      )}
    </div>
  );
}
