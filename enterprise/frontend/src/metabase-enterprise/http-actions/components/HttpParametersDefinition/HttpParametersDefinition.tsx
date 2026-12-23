import { c, t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { DataTestSection } from "metabase/common/data-studio/components/DataTestSection";
import { Card, Stack } from "metabase/ui";
import type { HttpAction, HttpActionDefinition } from "metabase-types/api";

import { HttpParameterCard } from "./HttpParameterCard";

type HttpParametersDefinitionProps = {
  definition: HttpActionDefinition;
  /** The names the request uses, with the service's. */
  templateNames: HttpAction["template_names"];
  /** The URL of the Definition tab, where the placeholders are. */
  definitionUrl: string;
};

/** The parameters of `definition`, each marked when no placeholder uses it, unless the request's names are unknown. */
export function HttpParametersDefinition({
  definition: { parameters = [] },
  templateNames,
  definitionUrl,
}: HttpParametersDefinitionProps) {
  return (
    <DataTestSection
      label={t`Parameters`}
      description={c(
        "{0} is a link to the Definition tab that reads 'the request'",
      ).jt`What the app passes to the action. Each one is {{params.name}} in ${(
        <Link key="request" to={definitionUrl} variant="brand">
          {t`the request`}
        </Link>
      )}.`}
    >
      {parameters.length > 0 ? (
        <Stack gap="md">
          {parameters.map((parameter) => (
            <HttpParameterCard
              key={parameter.slug}
              parameter={parameter}
              isUsed={templateNames?.params.includes(parameter.slug) ?? true}
            />
          ))}
        </Stack>
      ) : (
        <Card p={0} shadow="none" withBorder>
          <ListEmptyState label={t`No parameters`} />
        </Card>
      )}
    </DataTestSection>
  );
}
