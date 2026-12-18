import { useListGlossaryQuery } from "metabase/api";

import { GlossaryTable } from "./GlossaryTable";
import {
  type UseGlossaryMutationsOptions,
  useGlossaryMutations,
} from "./use-glossary-mutations";

type GlossaryProps = UseGlossaryMutationsOptions;

/** The glossary table wired to the API; the callbacks report each saved change. */
export function Glossary(props: GlossaryProps) {
  const { data, isLoading } = useListGlossaryQuery();
  const glossary = data?.data ?? [];
  const canWrite = data?.can_write ?? false;
  const { createTerm, updateTerm, deleteTerm } = useGlossaryMutations(props);

  return (
    <GlossaryTable
      glossary={glossary}
      isLoading={isLoading}
      readOnly={!canWrite}
      onCreate={createTerm}
      onEdit={updateTerm}
      onDelete={deleteTerm}
    />
  );
}
