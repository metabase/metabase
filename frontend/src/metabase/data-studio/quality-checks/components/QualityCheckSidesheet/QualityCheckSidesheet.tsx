import { t } from "ttag";

import { NotFound } from "metabase/common/components/ErrorPages";
import { Sidesheet } from "metabase/common/components/Sidesheet";

import type {
  QualityCheck,
  QualityCheckId,
  UpdateQualityCheckRequest,
} from "../../types";

import { QualityCheckDetails } from "./QualityCheckDetails";
import { QualityCheckRunHistory } from "./QualityCheckRunHistory";
import { QualityCheckSettings } from "./QualityCheckSettings";
import { QualityCheckSidesheetActions } from "./QualityCheckSidesheetActions";

type QualityCheckSidesheetProps = {
  /** `undefined` when the URL names a check that doesn't exist */
  check: QualityCheck | undefined;
  isRunning: boolean;
  /** Whether a dialog is open above the sheet, which then leaves Escape to it */
  isDialogOpen: boolean;
  previousCheckId: QualityCheckId | undefined;
  nextCheckId: QualityCheckId | undefined;
  onNavigate: (checkId: QualityCheckId) => void;
  onRun: (check: QualityCheck) => void;
  onUpdate: (check: QualityCheck, request: UpdateQualityCheckRequest) => void;
  onCopyLink: (check: QualityCheck) => void;
  onDelete: (check: QualityCheck) => void;
  onClose: () => void;
};

export function QualityCheckSidesheet({
  check,
  isRunning,
  isDialogOpen,
  previousCheckId,
  nextCheckId,
  onNavigate,
  onRun,
  onUpdate,
  onCopyLink,
  onDelete,
  onClose,
}: QualityCheckSidesheetProps) {
  if (check === undefined) {
    return (
      <Sidesheet title={t`Quality check`} isOpen onClose={onClose}>
        <NotFound message={t`We couldn't find that quality check.`} />
      </Sidesheet>
    );
  }

  return (
    <Sidesheet
      title={check.name}
      isOpen
      closeOnEscape={!isDialogOpen}
      actions={
        <QualityCheckSidesheetActions
          isRunning={isRunning}
          previousCheckId={previousCheckId}
          nextCheckId={nextCheckId}
          onNavigate={onNavigate}
          onRun={() => onRun(check)}
          onCopyLink={() => onCopyLink(check)}
          onDelete={() => onDelete(check)}
        />
      }
      onClose={onClose}
    >
      <QualityCheckDetails check={check} />
      <QualityCheckSettings
        key={check.id}
        check={check}
        onUpdate={(request) => onUpdate(check, request)}
      />
      <QualityCheckRunHistory check={check} />
    </Sidesheet>
  );
}
