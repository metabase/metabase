import { useMemo } from "react";
import { c, t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { Card, Stack } from "metabase/ui";
import type { HttpActionDefinition } from "metabase-types/api";

import { getParameterItems } from "../../utils";
import { DefinitionSection } from "../HttpDefinitionParts";

import { HttpParameterCard } from "./HttpParameterCard";

type HttpParametersDefinitionProps = {
  definition: HttpActionDefinition;
  /** The URL of the Definition tab, where the placeholders that add parameters are. */
  definitionUrl: string;
};

/** The parameters of `definition`, those its placeholders add included. */
export function HttpParametersDefinition({
  definition,
  definitionUrl,
}: HttpParametersDefinitionProps) {
  const items = useMemo(() => getParameterItems(definition), [definition]);

  return (
    <DefinitionSection
      label={t`Parameters`}
      description={c(
        "{0} is a link to the Definition tab that reads 'the request'",
      )
        .jt`What the app passes to the action, one per {{params.name}} placeholder in ${(
        <Link key="request" to={definitionUrl} variant="brand">
          {t`the request`}
        </Link>
      )}. A placeholder that names no parameter adds one.`}
    >
      {items.length > 0 ? (
        <Stack gap="md">
          {items.map((item) => (
            <HttpParameterCard key={item.parameter.slug} item={item} />
          ))}
        </Stack>
      ) : (
        <Card p={0} shadow="none" withBorder>
          <ListEmptyState
            label={t`The request has no {{params.name}} placeholders.`}
          />
        </Card>
      )}
    </DefinitionSection>
  );
}
