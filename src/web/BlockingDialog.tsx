import * as Dialog from '@radix-ui/react-dialog';
import styled from '@emotion/styled';
import { Button } from './ui';

/** Covers the blurred dashboard with its one way on: `action`. */
export function BlockingDialog({
  title,
  action,
  onAction,
}: {
  title: string;
  action: string;
  onAction: () => void;
}) {
  return (
    <Dialog.Root open>
      <Dialog.Portal>
        <Backdrop />
        <DialogPanel aria-describedby={undefined}>
          <DialogTitle>{title}</DialogTitle>
          <Button onClick={onAction}>{action}</Button>
        </DialogPanel>
      </Dialog.Portal>
    </Dialog.Root>
  );
}

export const Backdrop = styled(Dialog.Overlay)({
  position: 'fixed',
  inset: 0,
  zIndex: 30,
  background: '#0006',
  backdropFilter: 'blur(6px)',
});
export const DialogPanel = styled(Dialog.Content)({
  position: 'fixed',
  top: '50%',
  left: '50%',
  zIndex: 30,
  display: 'grid',
  justifyItems: 'center',
  gap: 16,
  width: 'min(360px, calc(100vw - 32px))',
  padding: 24,
  border: '1px solid var(--border)',
  borderRadius: 14,
  background: 'var(--surface)',
  boxShadow: '0 4px 16px #0003',
  transform: 'translate(-50%, -50%)',
});
export const DialogTitle = styled(Dialog.Title)({
  margin: 0,
  fontSize: '0.9375rem',
  fontWeight: 500,
  lineHeight: 1.3,
  textAlign: 'center',
});
