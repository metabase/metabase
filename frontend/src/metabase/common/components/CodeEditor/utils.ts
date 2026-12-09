/* eslint-disable @typescript-eslint/no-unsafe-argument, @typescript-eslint/no-unsafe-call, @typescript-eslint/no-unsafe-return -- FIXME: any-typed values */
import { html } from "@codemirror/lang-html";
import { javascript } from "@codemirror/lang-javascript";
import { json } from "@codemirror/lang-json";
import { markdown, markdownLanguage } from "@codemirror/lang-markdown";
import { python } from "@codemirror/lang-python";
import { sql } from "@codemirror/lang-sql";
import {
  LanguageDescription,
  StreamLanguage,
  indentUnit,
  syntaxHighlighting,
} from "@codemirror/language";
import { clojure } from "@codemirror/legacy-modes/mode/clojure";
import { pug } from "@codemirror/legacy-modes/mode/pug";
import { ruby } from "@codemirror/legacy-modes/mode/ruby";
import { simpleMode } from "@codemirror/legacy-modes/mode/simple-mode";
import { unifiedMergeView } from "@codemirror/merge";
import type { Extension } from "@codemirror/state";
import { handlebarsLanguage as handlebars } from "@xiechao/codemirror-lang-handlebars";
import { useMemo } from "react";
import _ from "underscore";

import { markdownMarkHighlighting } from "metabase/ui/syntax";

import { graphql } from "./graphql";
import type { CodeLanguage } from "./types";

export function useExtensions({
  language,
  extensions,
  originalValue,
  proposedValue,
}: {
  language?: CodeLanguage | Extension;
  extensions?: Extension[];
  originalValue?: string;
  proposedValue?: string;
}) {
  return useMemo(() => {
    const hasProposed = !!originalValue && !!proposedValue;

    return _.compact([
      ...(extensions ?? []),
      language && getLanguageExtension(language),
      hasProposed &&
        unifiedMergeView({
          original: originalValue,
          mergeControls: false,
        }),
    ]);
  }, [language, extensions, originalValue, proposedValue]);
}

export function getLanguageExtension(
  language: CodeLanguage | Extension,
): Extension {
  if (typeof language !== "string") {
    return language;
  }

  switch (language) {
    case "clojure":
      return StreamLanguage.define(clojure);
    case "graphql":
      return StreamLanguage.define(simpleMode(graphql));
    case "html":
      return html();
    case "json":
      return json();
    case "markdown":
      return [
        markdown({
          codeLanguages: [
            LanguageDescription.of({
              name: "sql",
              support: sql(),
            }),
          ],
        }),
        syntaxHighlighting(markdownMarkHighlighting(markdownLanguage)),
      ];
    case "python":
      return [python(), indentUnit.of("    ")];
    case "mustache":
      return handlebars;
    case "pug":
      return StreamLanguage.define(pug);
    case "ruby":
      return StreamLanguage.define(ruby);
    case "typescript":
      return javascript({
        jsx: true,
        typescript: language === "typescript",
      });
    case "sql":
      return sql();
  }
}
