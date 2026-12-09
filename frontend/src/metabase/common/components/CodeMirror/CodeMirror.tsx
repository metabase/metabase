import { useMergedRef } from "@mantine/hooks";
import ReactCodeMirror, {
  type ReactCodeMirrorProps,
  type ReactCodeMirrorRef,
} from "@uiw/react-codemirror";
import cx from "classnames";
import { type Ref, forwardRef, useRef } from "react";

import S from "./CodeMirror.module.css";
import { type HighlightRange, useHighlightRanges } from "./highlights";
import { type ExtensionOptions, useBasicSetup, useExtensions } from "./utils";

export type CodeMirrorProps = ReactCodeMirrorProps &
  ExtensionOptions & {
    highlightRanges?: HighlightRange[];
  };

export const CodeMirror = forwardRef(function CodeMirrorInner(
  props: CodeMirrorProps,
  ref: Ref<ReactCodeMirrorRef>,
) {
  const {
    className,
    basicSetup,
    highlightRanges,
    onFormat,
    autoFocus,
    autoCorrect,
    tabIndex,
    matchBrackets,
    indentWithTab,
    tabMovesFocus,
    extensions,
    ...rest
  } = props;

  const extendedExtensions = useExtensions({
    extensions,
    onFormat,
    autoFocus,
    autoCorrect,
    tabIndex,
    matchBrackets,
    tabMovesFocus,
  });

  const localRef = useRef<ReactCodeMirrorRef>(null);
  const mergedRef = useMergedRef(localRef, ref);

  useHighlightRanges(localRef, highlightRanges);
  const setup = useBasicSetup(basicSetup);

  return (
    <ReactCodeMirror
      ref={mergedRef}
      {...rest}
      autoFocus={autoFocus}
      indentWithTab={tabMovesFocus ? false : indentWithTab}
      className={cx(S.editor, className)}
      basicSetup={setup}
      extensions={extendedExtensions}
    />
  );
});
