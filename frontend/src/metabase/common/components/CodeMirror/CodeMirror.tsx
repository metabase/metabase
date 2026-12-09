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
    indentWithTab,
    tabMovesFocus,
    editable,
    readOnly,
    extensions,
    ...rest
  } = props;

  const isEditable = editable !== false;
  // a non-editable editor would take focus from the page on mount
  const shouldAutoFocus = autoFocus && isEditable;
  const extendedExtensions = useExtensions({
    extensions,
    onFormat,
    autoFocus: shouldAutoFocus,
    autoCorrect,
    tabIndex,
    tabMovesFocus,
    editable,
  });

  const localRef = useRef<ReactCodeMirrorRef>(null);
  const mergedRef = useMergedRef(localRef, ref);

  useHighlightRanges(localRef, highlightRanges);
  const setup = useBasicSetup(basicSetup);

  return (
    <ReactCodeMirror
      ref={mergedRef}
      {...rest}
      autoFocus={shouldAutoFocus}
      indentWithTab={tabMovesFocus ? false : indentWithTab}
      className={cx(S.editor, { [S.notEditable]: !isEditable }, className)}
      basicSetup={setup}
      editable={editable}
      // key bindings reach a non-editable editor once it has focus; the
      // read-only state makes the editing commands decline
      readOnly={readOnly || !isEditable}
      extensions={extendedExtensions}
    />
  );
});
