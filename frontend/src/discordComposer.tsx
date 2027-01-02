import { Extension, InputRule, Node } from "@tiptap/core";
import type { JSONContent } from "@tiptap/core";
import { Plugin, PluginKey } from "@tiptap/pm/state";
import { EditorContent, useEditor } from "@tiptap/react";
import { StarterKit } from "@tiptap/starter-kit";
import { Suggestion, exitSuggestion } from "@tiptap/suggestion";
import type { SuggestionKeyDownProps, SuggestionProps } from "@tiptap/suggestion";
import { Fragment, useEffect, useId, useRef, useState } from "react";
import { emojiImageUrl, loadStandardEmoji, searchEmoji, serverEmoji } from "./emojiCatalog";
import type { EmojiChoice, GuildEmoji } from "./emojiCatalog";
import { EmojiGlyph, MessageEmojiPicker } from "./messageEmojiPicker";

const tokenPattern = /<(?:(a?):([\w]{1,64}):(\d{1,20})|@&(\d{1,20}))>/g;
const emojiKey = new PluginKey("discord-emoji-suggestions");
const roleKey = new PluginKey("discord-role-suggestions");
const noRoles: Record<string, string> = {};

type Token = { value: string; label: string; image?: string };
type Choice = { token: Token; emoji?: EmojiChoice };
type Menu = { key: PluginKey; choices: Choice[]; command: (choice: Choice) => void; active: number };

function discordParts(value: string, names: Record<string, string>): (string | Token)[] {
  const parts: (string | Token)[] = [];
  let end = 0;
  for (const match of value.matchAll(tokenPattern)) {
    if (match.index > end) parts.push(value.slice(end, match.index));
    const [tag, animated, emoji, emojiId, roleId] = match;
    parts.push(emojiId ? { value: tag, label: `:${emoji}:`, image: emojiImageUrl(emojiId, animated === "a") }
      : { value: tag, label: `@${names[roleId] ?? "Unknown role"}` });
    end = match.index + tag.length;
  }
  if (end < value.length) parts.push(value.slice(end));
  return parts;
}

function inlineContent(value: string, roles: Record<string, string>): JSONContent[] {
  return discordParts(value, roles).map(part => typeof part === "string"
    ? { type: "text", text: part }
    : { type: "discordToken", attrs: part });
}

function documentContent(value: string, roles: Record<string, string>): JSONContent {
  return { type: "doc", content: value.split("\n").map(line => ({
    type: "paragraph", content: inlineContent(line, roles),
  })) };
}

function choiceFor(emoji: EmojiChoice): Choice {
  return { emoji, token: { value: emoji.value, label: `:${emoji.name}:`, image: emoji.image } };
}

function insertable(choice: Choice): JSONContent {
  return !choice.emoji || choice.token.image
    ? { type: "discordToken", attrs: choice.token }
    : { type: "text", text: choice.token.value };
}

const discordToken = Node.create({
  name: "discordToken",
  group: "inline",
  inline: true,
  atom: true,
  addAttributes() {
    return { value: { default: "" }, label: { default: "" }, image: { default: null } };
  },
  renderHTML({ node }) {
    const { image, label } = node.attrs as Token;
    return image ? ["img", { class: "discord-emoji", src: image, alt: label, title: label, draggable: "false" }]
      : ["span", { class: "discord-role-token" }, label];
  },
  renderText({ node }) {
    return (node.attrs as Token).value;
  },
});

const baseEditor = StarterKit.configure({
  blockquote: false, bold: false, bulletList: false, code: false, codeBlock: false, dropcursor: false,
  gapcursor: false, heading: false, horizontalRule: false, italic: false, link: false, listItem: false,
  listKeymap: false, orderedList: false, strike: false, underline: false, trailingNode: false,
});

function composerSuggestions(
  directory: () => { emojis: GuildEmoji[]; roles: Record<string, string> },
  unicode: () => EmojiChoice[],
  callbacks: (key: PluginKey) => {
    onStart: (props: SuggestionProps<Choice, Choice>) => void;
    onUpdate: (props: SuggestionProps<Choice, Choice>) => void;
    onExit: () => void;
    onKeyDown: (props: SuggestionKeyDownProps) => boolean;
  },
) {
  return Extension.create({
    name: "discordComposerSuggestions",
    addInputRules() {
      return [new InputRule({
        find: /(?:^|\s)(:([\w+-]{1,64}):)$/,
        handler: ({ state, range, match }) => {
          const query = match[2].toLowerCase();
          const choice = [...serverEmoji(directory().emojis), ...unicode()]
            .find(item => item.shortcodes.includes(query));
          if (!choice) return null;
          const token = choiceFor(choice).token;
          const node = token.image ? state.schema.nodes.discordToken.create(token) : state.schema.text(token.value);
          const start = range.from + match[0].length - match[1].length;
          state.tr.replaceWith(start, range.to, node);
        },
      })];
    },
    addProseMirrorPlugins() {
      const editor = this.editor;
      return [
        new Plugin({ props: { handlePaste: (_, event) => {
          const text = event.clipboardData?.getData("text/plain");
          if (!text) return false;
          event.preventDefault();
          const normalized = text.replace(/\r\n?/g, "\n");
          const content = normalized.includes("\n") ? documentContent(normalized, directory().roles).content
            : inlineContent(normalized, directory().roles);
          return editor.commands.insertContent(content ?? []);
        } } }),
        Suggestion<Choice, Choice>({
          pluginKey: emojiKey, editor, char: ":",
          items: async ({ query }) => {
            const server = serverEmoji(directory().emojis);
            const matches = await loadStandardEmoji().catch(() => []);
            return searchEmoji([...server, ...matches], query, 8).map(choiceFor);
          },
          command: ({ range, props }) => {
            editor.chain().focus().insertContentAt(range, [insertable(props), { type: "text", text: " " }]).run();
          },
          render: () => callbacks(emojiKey),
        }),
        Suggestion<Choice, Choice>({
          pluginKey: roleKey, editor, char: "@", allowSpaces: true,
          items: ({ query }) => Object.entries(directory().roles)
            .filter(([, name]) => name.toLowerCase().includes(query.trim().toLowerCase()))
            .sort(([, a], [, b]) => a.localeCompare(b))
            .slice(0, 8).map(([id, name]) => ({ token: { value: `<@&${id}>`, label: `@${name}` } })),
          command: ({ range, props }) => {
            editor.chain().focus().insertContentAt(range, [insertable(props), { type: "text", text: " " }]).run();
          },
          render: () => callbacks(roleKey),
        }),
      ];
    },
  });
}

export function DiscordContent({ value, roles = noRoles }: { value: string; roles?: Record<string, string> }) {
  return <>{discordParts(value, roles).map((part, index) => <Fragment key={index}>
    {typeof part === "string" ? part : part.image
      ? <img className="discord-emoji" src={part.image} alt={part.label} title={part.label} />
      : <span className="discord-role-token">{part.label}</span>}
  </Fragment>)}</>;
}

export function DiscordComposer({ value, onChange, emojis, roles = noRoles, label = "Message text", placeholder, maxLength, disabled }: {
  value: string;
  onChange: (value: string) => void;
  emojis: GuildEmoji[];
  roles?: Record<string, string>;
  label?: string;
  placeholder?: string;
  maxLength: number;
  disabled?: boolean;
}) {
  const id = useId();
  const suggestionsId = `${id}-suggestions`;
  const [menu, setMenu] = useState<Menu>();
  const menuRef = useRef<Menu>(undefined);
  const latest = useRef({ onChange, emojis, roles });
  const standard = useRef<EmojiChoice[]>([]);
  useEffect(() => { latest.current = { onChange, emojis, roles }; }, [onChange, emojis, roles]);

  function updateMenu(next?: Menu) {
    menuRef.current = next;
    setMenu(next);
  }

  function showSuggestions(key: PluginKey, props: SuggestionProps<Choice, Choice>) {
    if (!props.items.length) {
      if (menuRef.current?.key === key) updateMenu();
      return;
    }
    updateMenu({ key, choices: props.items, command: props.command, active: 0 });
  }

  function suggestionCallbacks(key: PluginKey) {
    return {
      onStart: (props: SuggestionProps<Choice, Choice>) => showSuggestions(key, props),
      onUpdate: (props: SuggestionProps<Choice, Choice>) => showSuggestions(key, props),
      onExit: () => { if (menuRef.current?.key === key) updateMenu(); },
      onKeyDown: ({ event, view }: SuggestionKeyDownProps) => {
        if (event.key === "Escape") {
          exitSuggestion(view, key);
          return true;
        }
        const current = menuRef.current;
        if (current?.key !== key) return false;
        if (event.key === "ArrowDown" || event.key === "ArrowUp") {
          const delta = event.key === "ArrowDown" ? 1 : -1;
          updateMenu({ ...current, active: (current.active + delta + current.choices.length) % current.choices.length });
          return true;
        }
        if (event.key === "Enter" || event.key === "Tab") {
          current.command(current.choices[current.active]);
          return true;
        }
        return false;
      },
    };
  }

  // oxlint-disable-next-line react/refs -- The extension reads these refs only from editor callbacks.
  const [suggestionsExtension] = useState(() =>
    composerSuggestions(() => latest.current, () => standard.current, suggestionCallbacks));

  const editor = useEditor({
    immediatelyRender: false,
    injectCSS: false,
    content: documentContent(value, roles),
    editable: !disabled,
    editorProps: { attributes: {
      id, role: "textbox", "aria-label": label, "aria-multiline": "true", class: "discord-compose-input",
      ...(placeholder ? { "aria-placeholder": placeholder } : {}),
    } },
    extensions: [baseEditor, discordToken, suggestionsExtension],
    onFocus: () => { void loadStandardEmoji().then(result => { standard.current = result; }).catch(() => {}); },
    onUpdate: ({ editor }) => latest.current.onChange(editor.getText({ blockSeparator: "\n" })),
  });

  useEffect(() => {
    if (editor && editor.getText({ blockSeparator: "\n" }) !== value) {
      editor.commands.setContent(documentContent(value, roles), { emitUpdate: false });
    }
  }, [editor, roles, value]);

  useEffect(() => {
    editor?.setEditable(!disabled, false);
  }, [disabled, editor]);

  useEffect(() => {
    if (!editor) return;
    const element = editor.view.dom;
    element.setAttribute("aria-autocomplete", "list");
    element.setAttribute("aria-describedby", `${id}-hint`);
    if (menu) {
      element.setAttribute("aria-controls", suggestionsId);
      element.setAttribute("aria-activedescendant", `${suggestionsId}-${menu.active}`);
    } else {
      element.removeAttribute("aria-controls");
      element.removeAttribute("aria-activedescendant");
    }
  }, [editor, id, menu, suggestionsId]);

  function insertEmoji(emoji: string) {
    if (!editor) return;
    editor.chain().focus().insertContent(inlineContent(emoji, roles)).run();
  }

  return <div className="discord-composer" onBlur={event => {
    if (editor && !event.currentTarget.contains(event.relatedTarget)) {
      exitSuggestion(editor.view, emojiKey);
      exitSuggestion(editor.view, roleKey);
    }
  }}>
    <span className="discord-composer-label">{label}</span>
    <div className="discord-compose-box" data-disabled={!!disabled}>
      <div className="discord-compose-editor">
        {placeholder && !value && <span className="discord-compose-placeholder" aria-hidden="true">{placeholder}</span>}
        <EditorContent editor={editor} />
      </div>
      <div className="discord-compose-toolbar">
        <MessageEmojiPicker label={`Add emoji to ${label.toLowerCase()}`} emojis={emojis} compact disabled={disabled} onSelect={insertEmoji} />
        {Object.keys(roles).length > 0 && <button className="secondary message-picker-trigger" type="button" disabled={disabled}
          aria-label="Insert role mention" title="Insert role mention" onMouseDown={event => event.preventDefault()}
          onClick={() => editor?.chain().focus().insertContent(" @").run()}>@</button>}
        <small id={`${id}-hint`} className={value.length > maxLength ? "field-error" : "muted"}>{value.length} / {maxLength}</small>
      </div>
    </div>
    {menu && !disabled && <div role="listbox" id={suggestionsId} aria-label="Message suggestions" className="message-suggestions">
      {menu.choices.map((choice, index) => <button key={choice.token.value} type="button" role="option" tabIndex={-1}
        id={`${suggestionsId}-${index}`} aria-selected={index === menu.active}
        className={index === menu.active ? "emoji-autocomplete-item active" : "emoji-autocomplete-item"}
        onMouseDown={event => event.preventDefault()} onClick={() => menu.command(choice)}>
        {choice.emoji && <EmojiGlyph choice={choice.emoji} />}{choice.token.label}
      </button>)}
    </div>}
  </div>;
}
