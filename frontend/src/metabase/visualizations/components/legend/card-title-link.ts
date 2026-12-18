import { createContext, useContext } from "react";

/**
 * PROTOTYPE (Version D): what a click on a dashboard card's title does, when it isn't opening the
 * card's question. A context, so that every chart type's own title gets it.
 */
export type CardTitleLink = {
  /** Where the title leads. Not set when it opens a menu instead. */
  target?: { href: string; onOpen: () => void };
  /** The heading of the title's menu */
  menuLabel?: string;
};

const CardTitleLinkContext = createContext<CardTitleLink | null>(null);

export const CardTitleLinkProvider = CardTitleLinkContext.Provider;

export const useCardTitleLink = () => useContext(CardTitleLinkContext);
