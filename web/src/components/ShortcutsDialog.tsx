import { Dialog } from 'radix-ui'
import { CloseButton, Kbd } from '@/components/ui/primitives'

const ROWS: [string[], string][] = [
  [['/'], 'Search'],
  [['j', 'k'], 'Next / previous job'],
  [['Enter'], 'Open the selected job'],
  [['Esc'], 'Close panel / clear search'],
  [['s'], 'Save'],
  [['a'], 'Mark applied'],
  [['h'], 'Hide'],
  [['n'], 'Show new jobs'],
  [['?'], 'This list'],
]

export function ShortcutsDialog({ open, onOpenChange }: { open: boolean; onOpenChange: (o: boolean) => void }) {
  return (
    <Dialog.Root open={open} onOpenChange={onOpenChange}>
      <Dialog.Portal>
        <Dialog.Overlay className="fixed inset-0 z-40 bg-black/30 data-[state=open]:animate-in data-[state=open]:fade-in-0" />
        <Dialog.Content
          aria-describedby={undefined}
          className="fixed top-1/2 left-1/2 z-50 w-[min(92vw,380px)] -translate-x-1/2 -translate-y-1/2 rounded-xl border bg-background p-5 shadow-2xl outline-none data-[state=open]:animate-in data-[state=open]:fade-in-0 data-[state=open]:zoom-in-95"
        >
          <div className="mb-3 flex items-center justify-between">
            <Dialog.Title className="text-[15px] font-semibold">Keyboard shortcuts</Dialog.Title>
            <CloseButton onClick={() => onOpenChange(false)} />
          </div>
          <ul className="divide-y text-[13px]">
            {ROWS.map(([keys, text]) => (
              <li key={text} className="flex items-center justify-between py-2">
                <span className="text-muted-foreground">{text}</span>
                <span className="flex gap-1">
                  {keys.map((k) => (
                    <Kbd key={k}>{k}</Kbd>
                  ))}
                </span>
              </li>
            ))}
          </ul>
        </Dialog.Content>
      </Dialog.Portal>
    </Dialog.Root>
  )
}
