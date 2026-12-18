import { produce } from "immer";

import {
  createConversation as _createConversation,
  addChainTool,
  appendChainReasoning,
  closeChain,
  endChainTool,
  ensureChain,
  startAgentMessage,
  startChainReasoning,
} from "./reducer-utils";
import type { MetabotConversationState } from "./types";

// the chain lives on the message being streamed into, so open one first
const createConversation = () =>
  produce(_createConversation(), (d) => startAgentMessage(d));

const partsOf = (convo: MetabotConversationState) =>
  convo.messages.flatMap((t) => t.parts);

const chainOf = (convo: MetabotConversationState) =>
  partsOf(convo).find((p) => p.type === "chain_of_thought");

describe("chain of thought lifecycle", () => {
  it("keeps one open chain across steps and settles it on close", () => {
    const convo = produce(createConversation(), (d) => {
      ensureChain(d);
      startChainReasoning(d);
      appendChainReasoning(d, "hi");
      addChainTool(d, { id: "t1", name: "analyze_data" });
      endChainTool(d, "t1");
      closeChain(d);
    });
    const chains = partsOf(convo).filter((p) => p.type === "chain_of_thought");
    expect(chains).toHaveLength(1);
    expect(chains[0]).toMatchObject({
      finished: true,
      steps: [
        { kind: "reasoning", text: "hi" },
        { kind: "tool", id: "t1", status: "ended" },
      ],
    });
  });

  it("marks a failed tool step as errored", () => {
    const convo = produce(createConversation(), (d) => {
      addChainTool(d, { id: "t1", name: "analyze_data" });
      endChainTool(d, "t1", true);
    });
    expect(chainOf(convo)?.steps).toEqual([
      expect.objectContaining({ kind: "tool", id: "t1", status: "errored" }),
    ]);
  });

  it("drops a shell that never gathered a step at turn teardown", () => {
    const convo = produce(createConversation(), (d) => {
      ensureChain(d);
      closeChain(d);
    });
    expect(chainOf(convo)).toBeUndefined();
  });
});

describe("chain tool step dedupe", () => {
  it("updates the existing step across a closed chain instead of re-adding it", () => {
    const convo = produce(createConversation(), (d) => {
      // tool-input-start, then answer text closes the chain, then
      // tool-input-available arrives late with the title
      addChainTool(d, { id: "t1", name: "search" });
      closeChain(d);
      addChainTool(d, { id: "t1", name: "search", title: "revenue" });
    });
    const chains = partsOf(convo).filter((p) => p.type === "chain_of_thought");
    expect(chains).toHaveLength(1);
    expect(chains[0].steps).toEqual([
      expect.objectContaining({ kind: "tool", id: "t1", title: "revenue" }),
    ]);
    expect(chains[0].finished).toBe(true);
  });
});
