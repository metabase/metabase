import { useEffect, useMemo, useState } from "react";

import type { SdkIframeEmbedSetupExperience } from "metabase/embedding/types";
import {
  paramFieldsFetched,
  useQuestionFromCardBuilder,
} from "metabase/metadata-store";
import { getSavedDashboardUiParameters } from "metabase/parameters/utils/dashboards";
import { useDispatch } from "metabase/redux";
import type { Card, Dashboard, Parameter } from "metabase-types/api";

type UseParameterListProps = {
  experience: SdkIframeEmbedSetupExperience;
  resource: Dashboard | Card | null;
};

export const useAvailableParameters = ({
  experience,
  resource,
}: UseParameterListProps) => {
  const dispatch = useDispatch();
  const buildQuestion = useQuestionFromCardBuilder();

  const [initialSnapshot, setInitialSnapshot] = useState<{
    experience: SdkIframeEmbedSetupExperience;
    resourceId: (Dashboard | Card)["id"];
    parameters: Parameter[];
  } | null>(null);

  // Extract parameters from the loaded dashboard/card
  const availableParameters = useMemo((): Parameter[] => {
    if (!resource) {
      return [];
    }

    if (experience === "dashboard") {
      // Unjustified type cast. FIXME
      const dashboard = resource as Dashboard;
      return getSavedDashboardUiParameters(
        dashboard.dashcards,
        dashboard.parameters,
        dashboard.param_fields,
      );
    } else if (experience === "chart") {
      // Unjustified type cast. FIXME
      const card = resource as Card;
      return buildQuestion(card).parameters();
    }

    return [];
  }, [resource, experience, buildQuestion]);

  const resourceId = resource?.id;
  // Discard uses the first parameter list for this resource, not later edits.
  let initialAvailableParameters = initialSnapshot?.parameters ?? null;
  if (
    resourceId !== initialSnapshot?.resourceId ||
    (resourceId != null && experience !== initialSnapshot?.experience)
  ) {
    initialAvailableParameters =
      resourceId != null ? availableParameters : null;
    setInitialSnapshot(
      resourceId != null
        ? { experience, resourceId, parameters: availableParameters }
        : null,
    );
  }

  useEffect(() => {
    if (resource && "param_fields" in resource && resource.param_fields) {
      // This is needed to make some parameter widget populate the dropdown list
      // otherwise they will use a normal text input
      dispatch(paramFieldsFetched(resource.param_fields));
    }
  }, [resource, dispatch]);

  return {
    availableParameters,
    initialAvailableParameters,
  };
};
