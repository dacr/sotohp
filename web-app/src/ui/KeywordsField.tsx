import { useState } from "react";
import { Icon } from "./icons";

export function KeywordsField({ value, onChange }: { value: string[]; onChange: (keywords: string[]) => void }) {
  const [text, setText] = useState("");
  const add = () => {
    const words = text.split(",").map((word) => word.trim()).filter(Boolean);
    if (words.length > 0) onChange([...new Set([...value, ...words])]);
    setText("");
  };
  return (
    <div className="field">
      <span>Keywords</span>
      <div className="chips-field">
        {value.map((keyword) => (
          <button key={keyword} type="button" className="chip" aria-label={`Remove ${keyword}`} onClick={() => onChange(value.filter((other) => other !== keyword))}>
            {keyword} <Icon name="close" size={14} />
          </button>
        ))}
        <input
          value={text}
          enterKeyHint="done"
          autoCapitalize="none"
          placeholder={value.length ? "Add another" : "Add a keyword"}
          aria-label="Add a keyword"
          onChange={(event) => (event.target.value.endsWith(",") ? add() : setText(event.target.value))}
          onBlur={add}
          onKeyDown={(event) => {
            if (event.key === "Enter" && !event.ctrlKey && !event.metaKey) {
              event.preventDefault();
              add();
            } else if (event.key === "Backspace" && !text && value.length > 0) onChange(value.slice(0, -1));
          }}
        />
      </div>
    </div>
  );
}
