import { Suspense, lazy, useEffect, useState } from "react";

import type { ExpressionWidgetProps } from "./ExpressionWidget";

let isExpressionWidgetLoaded = false;

// The widget carries the expression editor and its CodeMirror extensions, which
// no route needs on first paint.
const importExpressionWidget = () =>
  import(
    /* webpackChunkName: "expression-editor" */
    "./ExpressionWidget"
  ).then((module) => {
    isExpressionWidgetLoaded = true;
    return module;
  });

/**
 * Start the download before the user asks for the widget, so opening it does not
 * wait on the network. Callers pair this with a `startTransition` around the
 * state change that opens it: the picker they are looking at stays on screen
 * until the whole widget is ready, so it appears complete rather than as a shell
 * that fills in.
 */
export const prefetchExpressionWidget = () => {
  void preloadExpressionWidget();
};

const preloadExpressionWidget = () =>
  // A failed background preload should not prevent a foreground import.
  importExpressionWidget().catch(() => undefined);

/**
 * Keep the popover shut during the preload. If it fails, allow the lazy
 * component to attempt the import when it renders.
 */
export const useExpressionWidgetChunk = () => {
  const [canOpen, setCanOpen] = useState(isExpressionWidgetLoaded);

  useEffect(() => {
    if (canOpen) {
      return;
    }

    let isCancelled = false;
    preloadExpressionWidget().then(() => {
      if (!isCancelled) {
        setCanOpen(true);
      }
    });

    return () => {
      isCancelled = true;
    };
  }, [canOpen]);

  return canOpen;
};

const LazyExpressionWidget = lazy(() =>
  importExpressionWidget().then(({ ExpressionWidget }) => ({
    default: ExpressionWidget,
  })),
);

export const ExpressionWidget = (props: ExpressionWidgetProps) => (
  <Suspense fallback={null}>
    <LazyExpressionWidget {...props} />
  </Suspense>
);
