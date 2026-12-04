import { CompletionContext } from "@codemirror/autocomplete";
import { EditorState } from "@codemirror/state";

import { getPlaceholderCompletionSource } from "./utils";

function getContext(doc: string): CompletionContext {
  return new CompletionContext(EditorState.create({ doc }), doc.length, false);
}

describe("getPlaceholderCompletionSource", () => {
  const source = getPlaceholderCompletionSource(() => [
    "params.deal_id",
    "user.email",
  ]);

  it("completes the placeholder being typed on the line, from its {{", () => {
    const doc = '{\n  "id": "{{par';

    expect(source(getContext(doc))).toEqual({
      from: doc.indexOf("{{"),
      options: [{ label: "{{params.deal_id}}" }],
      filter: false,
    });
  });

  it("completes nothing outside a placeholder", () => {
    expect(source(getContext('{"id": "{{params.deal_id}}'))).toBeNull();
  });
});
