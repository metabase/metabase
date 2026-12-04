import cx from "classnames";
import {
  type ComponentProps,
  type ReactNode,
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import { P, isMatching } from "ts-pattern";
import { t } from "ttag";

import { EmptyState } from "metabase/common/components/EmptyState";
import { ErrorDetails } from "metabase/common/components/ErrorDetails/ErrorDetails";
import { GenericError, NotFound } from "metabase/common/components/ErrorPages";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import CS from "metabase/css/core/index.css";
import QueryBuilderS from "metabase/css/query_builder.module.css";
import { getUserIsAdmin } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { useParams } from "metabase/router";
import { useSetting } from "metabase/settings";
import { Box, Button, Flex, Icon } from "metabase/ui";
import { replaceLocation } from "metabase/utils/dom";
import { useGetDataAppQuery } from "metabase-enterprise/api";

import { installHostBroker } from "../../../broker/host-broker";
import {
  DATA_APP_ACTION_MISSING_ERROR_CODE,
  DATA_APP_ERROR_MESSAGE_TYPE,
  DATA_APP_LOAD_TIMEOUT_MS,
  DATA_APP_OUTDATED_ERROR_CODE,
  DATA_APP_READY_MESSAGE_TYPE,
  DATA_APP_ROUTE_MESSAGE_TYPE,
  type DataAppBundleErrorMessage,
  getMissingActionsDataAppMessage,
  getOutdatedDataAppMessage,
} from "../../../constants";
import {
  attachIframeUrlMirror,
  mirrorIframePath,
} from "../../lib/attach-iframe-url-mirror";
import { deriveIframeSrc } from "../../lib/derive-iframe-src";
import { getOriginMismatch } from "../../lib/get-origin-mismatch";
import { isCrossOriginError } from "../../lib/is-cross-origin-error";
import { isDataAppMessage } from "../../lib/is-data-app-message";

import S from "./DataAppView.module.css";

const OUTDATED_ERROR_PATTERN = {
  status: 409,
  data: { "error-code": DATA_APP_OUTDATED_ERROR_CODE, message: P.string },
};

const ACTION_MISSING_ERROR_PATTERN = {
  status: 409,
  data: { "error-code": DATA_APP_ACTION_MISSING_ERROR_CODE, message: P.string },
};

const CenteredEmptyState = ({
  children,
  ...props
}: ComponentProps<typeof EmptyState> & { children?: ReactNode }) => (
  <Flex direction="column" w="100%" h="100%" justify="center" align="center">
    <EmptyState {...props} />
    {children}
  </Flex>
);

/**
 * Where the app's iframe is served from: the isolated origin when `MB_ISOLATED_ORIGIN`
 * is set, and this page then makes the app's instance requests (see
 * `broker/host-broker`). Only the site URL's origin may frame the app there, so a page
 * on another origin gets an `originMismatch`, and a loopback one is moved at once.
 */
function useDataAppFrameOrigin() {
  const isolatedOrigin = useSetting("isolated-origin");
  const siteUrl = useSetting("site-url");
  const originMismatch = useMemo(
    () => (isolatedOrigin ? getOriginMismatch(siteUrl, window.location) : null),
    [isolatedOrigin, siteUrl],
  );

  useEffect(() => {
    if (originMismatch?.kind === "redirect") {
      replaceLocation(originMismatch.url);
    }
  }, [originMismatch]);

  return {
    isolatedOrigin,
    frameOrigin: isolatedOrigin ?? window.location.origin,
    originMismatch,
  };
}

/**
 * /apps/:slug(/*) — renders the requested data-app inside an isolated
 * iframe, mirroring the iframe's internal route into the parent's URL.
 *
 * Sync semantics:
 *   - Parent → iframe: only on initial mount. The parent's current
 *     sub-path is read once and appended to the iframe's `src`. Later
 *     parent navigations are ignored (re-mounting the iframe is what
 *     would happen, and that's both expensive and against the design).
 *   - Iframe → parent: continuous. Every `pushState` / `replaceState` /
 *     `popstate` inside the iframe updates the parent's URL via
 *     `replaceState` (no parent reload, no extra history entry).
 *
 * The data-app bundle itself knows nothing about either direction —
 * it just uses React Router as if it were the top-level app.
 */
type DataAppViewProps = {
  slug?: string;
  enableUrlMirroring?: boolean;
  enableDrafts?: boolean;
};

export function DataAppView(props: DataAppViewProps = {}) {
  const { slug: slugParam = "" } = useParams<{ slug: string }>();
  const slug = props.slug ?? slugParam;

  // The iframe `src` is read once and the broker stamps this slug on its requests, so
  // a new slug must remount: otherwise the old app's code would run under the new
  // app's identity.
  return <DataAppFrame key={slug} {...props} slug={slug} />;
}

function DataAppFrame({
  slug,
  enableUrlMirroring = false,
  enableDrafts = false,
}: DataAppViewProps & { slug: string }) {
  const validSlug = slug.length > 0;

  const { isolatedOrigin, frameOrigin, originMismatch } =
    useDataAppFrameOrigin();
  const isCrossOrigin = isolatedOrigin !== null;
  const isIsolatedOriginMisconfigured = useSetting(
    "isolated-origin-misconfigured?",
  );
  const isAdmin = useSelector(getUserIsAdmin);

  const iframeRef = useRef<HTMLIFrameElement | null>(null);
  const [iframeEl, setIframeElState] = useState<HTMLIFrameElement | null>(null);
  const setIframeEl = useCallback((el: HTMLIFrameElement | null) => {
    iframeRef.current = el;
    setIframeElState(el);
  }, []);

  const [appReady, setAppReady] = useState(false);
  const [bundleError, setBundleError] =
    useState<DataAppBundleErrorMessage | null>(null);
  // Diagnostic string for the "Show error details" toggle; non-null once the
  // iframe fails to load (blocked / unreachable / hung), which drives the error UI.
  const [loadError, setLoadError] = useState<string | null>(null);

  // Read parent path → iframe src ONCE; never re-derive on later renders.
  const [src] = useState(() =>
    validSlug ? deriveIframeSrc(slug, isolatedOrigin) : "",
  );

  const {
    data: meta,
    isLoading: metaLoading,
    error: metaError,
  } = useGetDataAppQuery(slug, { skip: !validSlug });

  useEffect(() => {
    if (!iframeEl || !isCrossOrigin) {
      return undefined;
    }
    return installHostBroker(iframeEl, frameOrigin, slug);
  }, [iframeEl, isCrossOrigin, frameOrigin, slug]);

  useEffect(() => {
    // This mirror reaches into the iframe's `history`, which works only same-origin.
    // A cross-origin iframe reports its route with a message instead (below).
    if (!iframeEl || !validSlug || !enableUrlMirroring || isCrossOrigin) {
      return undefined;
    }

    let detach: (() => void) | null = null;

    const onLoad = () => {
      // The iframe can navigate cross-origin — a form submitting to an allowed
      // external host, or the chrome-error page from a blocked navigation — and a
      // cross-origin `contentWindow` throws on access. Mirroring only works
      // same-origin, so tear down the old mirror and skip re-attaching if so.
      try {
        detach?.();
        detach = null;

        const win = iframeEl.contentWindow;

        if (win) {
          detach = attachIframeUrlMirror(win, slug);
        }
      } catch (error) {
        detach = null;
        // Expected only for a cross-origin frame; rethrow anything else so mirror
        // bugs surface.
        if (!isCrossOriginError(error)) {
          throw error;
        }
      }
    };

    iframeEl.addEventListener("load", onLoad);

    // If the iframe already loaded before the effect ran, attach now.
    if (iframeEl.contentWindow?.document.readyState === "complete") {
      onLoad();
    }

    return () => {
      iframeEl.removeEventListener("load", onLoad);
      detach?.();
    };
  }, [iframeEl, slug, validSlug, enableUrlMirroring, isCrossOrigin]);

  useEffect(() => {
    const onMessage = (event: MessageEvent) => {
      if (event.origin !== frameOrigin) {
        return;
      }

      const iframeWindow = iframeRef.current?.contentWindow;

      // Only trust messages from our own iframe
      if (!iframeWindow || event.source !== iframeWindow) {
        return;
      }

      const data: unknown = event.data;

      if (isDataAppMessage(data, DATA_APP_ERROR_MESSAGE_TYPE)) {
        setBundleError({
          type: DATA_APP_ERROR_MESSAGE_TYPE,
          notReady: Boolean(data.notReady),
          message: typeof data.message === "string" ? data.message : undefined,
          stack: typeof data.stack === "string" ? data.stack : undefined,
        });
        return;
      }

      if (isDataAppMessage(data, DATA_APP_READY_MESSAGE_TYPE)) {
        setAppReady(true);
        return;
      }

      if (
        isCrossOrigin &&
        enableUrlMirroring &&
        isDataAppMessage(data, DATA_APP_ROUTE_MESSAGE_TYPE) &&
        typeof data.path === "string"
      ) {
        mirrorIframePath(data.path, slug);
      }
    };

    window.addEventListener("message", onMessage);

    return () => window.removeEventListener("message", onMessage);
  }, [frameOrigin, isCrossOrigin, enableUrlMirroring, slug]);

  // The iframe can fail to load without ever posting back — blocked by a CSP
  // `frame-src` violation, unreachable, or hung — which would otherwise leave the
  // loading overlay spinning forever. Surface an error via a CSP-violation signal
  // (instant, the cross-origin misconfiguration case) and a timeout backstop.
  useEffect(() => {
    // Stop once anything resolves the wait — including a `loadError` already set
    // by the CSP signal — so the timeout can't clobber a more specific message.
    if (!validSlug || appReady || bundleError || loadError) {
      return undefined;
    }

    const onViolation = (event: SecurityPolicyViolationEvent) => {
      if (
        event.effectiveDirective.startsWith("frame-src") &&
        event.blockedURI.startsWith(frameOrigin)
      ) {
        setLoadError(
          t`Frame ${event.blockedURI} was blocked by the browser’s content security policy.`,
        );
      }
    };

    document.addEventListener("securitypolicyviolation", onViolation);

    const timer = window.setTimeout(
      () =>
        setLoadError(
          t`The data app didn’t load within ${DATA_APP_LOAD_TIMEOUT_MS / 1000} seconds. The frame may be unreachable.`,
        ),
      DATA_APP_LOAD_TIMEOUT_MS,
    );

    return () => {
      document.removeEventListener("securitypolicyviolation", onViolation);
      window.clearTimeout(timer);
    };
  }, [validSlug, appReady, bundleError, loadError, frameOrigin]);

  if (!validSlug) {
    return (
      <NotFound
        title={t`Data app not found`}
        message={t`This data app doesn’t exist or has been disabled.`}
      />
    );
  }

  // The server refuses the app's document then, so the frame would never report back.
  if (isIsolatedOriginMisconfigured) {
    return (
      <CenteredEmptyState
        title={t`Data apps are unavailable`}
        message={
          isAdmin
            ? t`MB_ISOLATED_ORIGIN is set to a value that can’t be used, so data apps are turned off. The server log says why.`
            : t`Ask an administrator for help.`
        }
        illustrationElement={<Icon name="warning" size={64} />}
      />
    );
  }

  if (originMismatch?.kind === "redirect") {
    return <LoadingAndErrorWrapper loading />;
  }

  if (originMismatch?.kind === "wrong-origin") {
    return (
      <CenteredEmptyState
        title={t`Open this data app at the main address`}
        message={t`Data apps don’t open at this address. Use the button below to open this one.`}
      >
        <Button component="a" href={originMismatch.url} variant="filled">
          {t`Open data app`}
        </Button>
      </CenteredEmptyState>
    );
  }

  if (metaLoading || (!meta && !metaError)) {
    return <LoadingAndErrorWrapper loading />;
  }

  if (meta?.enabled === false && !enableDrafts) {
    return (
      <NotFound
        title={t`Data app not found`}
        message={t`This data app doesn’t exist or has been disabled.`}
      />
    );
  }

  if (metaError || !meta) {
    // A disabled or non-existent app 404s from the metadata endpoint; anything
    // else is an unexpected failure.
    const status =
      metaError && typeof metaError === "object" && "status" in metaError
        ? metaError.status
        : undefined;

    if (!metaError || status === 404) {
      return (
        <NotFound
          title={t`Data app not found`}
          message={t`This data app doesn’t exist or has been disabled.`}
        />
      );
    }

    if (isMatching(OUTDATED_ERROR_PATTERN, metaError)) {
      return (
        <CenteredEmptyState
          title={t`This data app is outdated`}
          message={metaError.data.message}
          illustrationElement={<Icon name="warning" size={64} />}
        />
      );
    }

    if (isMatching(ACTION_MISSING_ERROR_PATTERN, metaError)) {
      return (
        <CenteredEmptyState
          title={t`This data app can’t be opened`}
          message={metaError.data.message}
          illustrationElement={<Icon name="warning" size={64} />}
        />
      );
    }

    if (status === 403) {
      return (
        <CenteredEmptyState
          title={t`You don’t have access to this data app`}
          message={t`Ask an administrator for access to this data app.`}
          illustrationElement={<Icon name="key" size={64} />}
        />
      );
    }

    return (
      <GenericError
        title={t`Couldn’t load this data app`}
        message={t`We ran into an error loading this data app. Try refreshing the page, or go back.`}
        details={metaError}
      />
    );
  }

  // An admin still gets the metadata, to manage the app; nobody gets its bundle.
  if (meta.outdated) {
    return (
      <CenteredEmptyState
        title={t`This data app is outdated`}
        message={getOutdatedDataAppMessage(meta.version)}
        illustrationElement={<Icon name="warning" size={64} />}
      />
    );
  }

  const missingActionIds = meta.missing_actions ?? [];
  if (missingActionIds.length > 0) {
    return (
      <CenteredEmptyState
        title={t`This data app can’t be opened`}
        message={getMissingActionsDataAppMessage(missingActionIds)}
        illustrationElement={<Icon name="warning" size={64} />}
      />
    );
  }

  if (bundleError) {
    if (bundleError.notReady) {
      return (
        <NotFound
          title={t`This data app isn’t ready yet`}
          message={t`This app has no bundle yet. Build it and push it, or wait for the connected repository to sync, then try again.`}
        />
      );
    }

    return (
      <CenteredEmptyState
        title={t`This data app couldn’t be loaded`}
        message={
          bundleError.message ||
          t`Something went wrong while loading this app. Try refreshing the page.`
        }
        illustrationElement={
          <div
            className={cx(
              QueryBuilderS.QueryErrorImage,
              QueryBuilderS.QueryErrorImageServerError,
            )}
          />
        }
      >
        <ErrorDetails
          className={CS.pt2}
          errorBoxClassName={S.stackTrace}
          details={bundleError.stack}
        />
      </CenteredEmptyState>
    );
  }

  if (loadError) {
    return (
      <GenericError
        title={t`Couldn’t load this data app`}
        message={t`This data app didn’t load. It may have been blocked or is unreachable. Try refreshing the page, or go back.`}
        details={loadError}
      />
    );
  }

  return (
    <Box pos="relative" h="100%">
      {!appReady && (
        <Box
          pos="absolute"
          bg="background_page-primary"
          style={{ inset: 0, zIndex: 1 }}
        >
          <LoadingAndErrorWrapper loading data-testid="data-app-loading" />
        </Box>
      )}

      {/*
        `allow-forms` is enabled so native form submissions can reach the app's
        declared `allowed_hosts`. The CSP `form-action` directive (see the data-app
        CSP in `security.clj` / the dev server) restricts submissions to exactly
        those hosts — with no `allowed_hosts` it is `'none'` — blocking any other
        target. Client-side `<form onSubmit>` (preventDefault) is unaffected.
      */}
      <iframe
        ref={setIframeEl}
        title={meta.name}
        src={src}
        sandbox="allow-scripts allow-same-origin allow-downloads allow-forms allow-modals allow-popups"
        allow="clipboard-write"
        style={{
          display: "block",
          width: "100%",
          height: "100%",
          border: 0,
        }}
      />
    </Box>
  );
}
