/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import cx from "classnames";
import { useCallback, useEffect, useMemo, useState } from "react";

import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { isRouteInSync } from "metabase/common/hooks/is-route-in-sync";
import { useFavicon } from "metabase/common/hooks/use-favicon";
import CS from "metabase/css/core/index.css";
import {
  addCardToDashboard,
  fetchDashboard,
  fetchDashboardCardData,
  navigateToNewCardFromDashboard,
  setEditingDashboard,
  toggleSidebar,
} from "metabase/dashboard/actions";
import { addEmptyCard } from "metabase/dashboard/components/CardQuerySidebar";
import { Dashboard } from "metabase/dashboard/components/Dashboard/Dashboard";
import {
  DASHBOARD_EDITING_ACTIONS,
  DASHBOARD_VIEW_ACTIONS,
} from "metabase/dashboard/components/DashboardHeader/DashboardHeaderButtonRow/constants";
import { DashboardLeaveConfirmationModal } from "metabase/dashboard/components/DashboardLeaveConfirmationModal";
import { useIsCardBuilder } from "metabase/dashboard/components/DashboardMode";
import { addDashboardQuestion } from "metabase/dashboard/components/QuestionPicker/actions";
import { SIDEBAR_NAME } from "metabase/dashboard/constants";
import {
  DashboardContextProvider,
  useDashboardContext,
} from "metabase/dashboard/context";
import { useDashboardUrlQuery } from "metabase/dashboard/hooks";
import { useAutoScrollToDashcard } from "metabase/dashboard/hooks/use-auto-scroll-to-dashcard";
import {
  usePageTitle,
  usePageTitleWithLoadingTime,
} from "metabase/hooks/use-page-title";
import { useOnMetabotDashboardSave } from "metabase/metabot";
import { useDispatch, useSelector } from "metabase/redux";
import { setErrorPage } from "metabase/redux/app";
import type { Location } from "metabase/router";
import { Outlet, useLocation, useNavigate, useParams } from "metabase/router";
import * as Urls from "metabase/urls";
import {
  parseHashOptions,
  parseSearchQuery,
  stringifyHashOptions,
} from "metabase/utils/browser";
import type { Dashboard as IDashboard } from "metabase-types/api";

import { useRegisterDashboardMetabotContext } from "../../hooks/use-register-dashboard-metabot-context";
import { getDocumentTitle, getFavicon, getIsEditing } from "../../selectors";

import { useDashboardLocationSync } from "./use-dashboard-location-sync";
import { useSlowCardNotification } from "./use-slow-card-notification";

function DashboardAppInner({ location }: { location: Location }) {
  useDashboardLocationSync({ location });
  const pageFavicon = useSelector(getFavicon);
  useFavicon({ favicon: pageFavicon });
  useSlowCardNotification();
  const { dashboard, loadingStartTime, isRunning } = useDashboardContext();
  const documentTitle = useSelector(getDocumentTitle);

  usePageTitleWithLoadingTime(documentTitle || dashboard?.name || "", {
    titleIndex: 2,
    startTime: loadingStartTime,
    isRunning,
  });
  usePageTitle("Dashboard", { titleIndex: 1 });

  return (
    <>
      <div className={cx(CS.shrinkBelowContentSize, CS.fullHeight)}>
        <DashboardLeaveConfirmationModal />
        <Dashboard />
        {/* For rendering modal urls */}
        <Outlet />
      </div>
    </>
  );
}

export const DASHBOARD_APP_ACTIONS = ({ isEditing }: { isEditing: boolean }) =>
  isEditing ? DASHBOARD_EDITING_ACTIONS : DASHBOARD_VIEW_ACTIONS;

export const DashboardApp = () => {
  const location = useLocation();
  const params = useParams();
  const dispatch = useDispatch();
  const isCardBuilder = useIsCardBuilder();
  const navigate = useNavigate();

  const [error, setError] = useState<string>();

  const parameterQueryParams = useMemo(
    () => parseSearchQuery(location.search),
    [location.search],
  );
  const dashboardId = Urls.extractEntityId(params.slug);

  useRegisterDashboardMetabotContext();

  // Metabot saves dashboards on the server, so the page reloads them in place: open sidebars and
  // filter values stay, and only cards whose query changed run again. An edit in progress isn't
  // reloaded, since that would drop the user's unsaved changes.
  const isEditing = useSelector(getIsEditing);
  const reloadDashboard = useCallback(async () => {
    if (isEditing || dashboardId == null) {
      return;
    }
    await dispatch(
      fetchDashboard({
        dashId: dashboardId,
        queryParams: parameterQueryParams,
        options: { preserveParameters: true },
      }),
    );
    await dispatch(
      fetchDashboardCardData({ reload: false, clearCache: false }),
    );
  }, [dispatch, isEditing, dashboardId, parameterQueryParams]);
  useOnMetabotDashboardSave(dashboardId, reloadDashboard);

  useDashboardUrlQuery(location);

  const extractHashOption = async (
    key: string,
    options: ReturnType<typeof parseHashOptions>,
  ) => {
    const { [key]: removed, ...restHashOptions } = options;
    return restHashOptions;
  };

  const onLoadDashboard = async (dashboard: IDashboard) => {
    let options: ReturnType<typeof parseHashOptions> = parseHashOptions(
      window.location.hash,
    );
    const editingOnLoad = options.edit;
    const addCardOnLoad = options.add != null ? Number(options.add) : undefined;

    try {
      if (editingOnLoad) {
        dispatch(setEditingDashboard(dashboard));
        options = await extractHashOption("edit", options);
      }

      if (addCardOnLoad != null && dashboardId != null) {
        options = await extractHashOption("add", options);
        const searchParams = new URLSearchParams(window.location.search);
        const tabParam = searchParams.get("tab");
        const tabId = tabParam ? parseInt(tabParam, 10) : null;

        dispatch(
          addCardToDashboard({
            dashId: dashboardId,
            cardId: addCardOnLoad,
            tabId,
          }),
        );
      }
      const hashString = stringifyHashOptions(options);
      const hash = hashString ? "#" + hashString : "";
      if (hash !== location.hash) {
        await navigate(
          { ...location, hash },
          { replace: true, state: location.state },
        );
      }
    } catch (error) {
      // 400: provided entity id format is invalid.
      if (
        error instanceof Response &&
        (error.status === 400 || error.status === 404)
      ) {
        setErrorPage({ ...error, context: "dashboard" });
      } else {
        console.error(error);
        // Unjustified type cast. FIXME
        setError(error as string);
      }
    }
  };

  const { autoScrollToDashcardId, reportAutoScrolledToDashcard } =
    useAutoScrollToDashcard(location);

  // A slug that yields no id (e.g. /dashboard/not-a-number) would otherwise
  // leave the provider waiting for a fetch that never starts (metabase#78725)
  useEffect(() => {
    if (dashboardId == null) {
      dispatch(setErrorPage({ status: 404 }));
    }
  }, [dashboardId, dispatch]);

  // Prevent rendering the dashboard app if the route is out of sync
  // metabase#65500
  if (!isRouteInSync(location.pathname)) {
    return null;
  }

  if (dashboardId == null) {
    return null;
  }

  return (
    <ErrorBoundary message={error}>
      <DashboardContextProvider
        dashboardId={dashboardId}
        parameterQueryParams={parameterQueryParams}
        autoScrollToDashcardId={autoScrollToDashcardId}
        reportAutoScrolledToDashcard={reportAutoScrolledToDashcard}
        onLoadWithoutCards={onLoadDashboard}
        onError={(error) => dispatch(setErrorPage(error))}
        navigateToNewCardFromDashboard={(opts) =>
          dispatch(navigateToNewCardFromDashboard(opts))
        }
        onNewQuestion={() => dispatch(addDashboardQuestion("notebook"))}
        onAddQuestion={(dashboard: IDashboard | null) => {
          dispatch(setEditingDashboard(dashboard));
          // PROTOTYPE: in "Card builder", "Add a chart" adds an empty card to
          // build on the dashboard
          dispatch(
            isCardBuilder
              ? addEmptyCard()
              : toggleSidebar(SIDEBAR_NAME.addQuestion),
          );
        }}
        dashboardActions={DASHBOARD_APP_ACTIONS}
        withTimelineEvents
      >
        <DashboardAppInner location={location} />
      </DashboardContextProvider>
    </ErrorBoundary>
  );
};
