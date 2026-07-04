import * as React from "react";
import {
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogFooter,
  DialogDescription,
} from "../../components/ui/dialog";
import { Input } from "../../components/ui/input";
import { Button } from "../../components/ui/button";
import { getApiBase, setApiBase } from "../../lib/api";
import { toast } from "sonner";

export function SettingsDialog({
  open,
  onOpenChange,
}: {
  open: boolean;
  onOpenChange: (o: boolean) => void;
}) {
  const [base, setBase] = React.useState(getApiBase());

  React.useEffect(() => {
    if (open) setBase(getApiBase());
  }, [open]);

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent>
        <DialogHeader>
          <DialogTitle>Connection</DialogTitle>
          <DialogDescription>
            Base URL of your running <code>ApiServer</code>. Point at the
            same host/port you passed to <code>--console</code>.
          </DialogDescription>
        </DialogHeader>
        <div className="space-y-3 py-2">
          <div>
            <label className="text-xs text-muted-foreground">API base</label>
            <Input
              value={base}
              onChange={(e) => setBase(e.target.value)}
              className="mt-1 font-mono text-sm"
              placeholder="http://localhost:8080"
            />
          </div>
        </div>
        <DialogFooter>
          <Button variant="outline" onClick={() => onOpenChange(false)}>
            Cancel
          </Button>
          <Button
            onClick={() => {
              setApiBase(base);
              toast.success("Connected to " + base.replace(/\/$/, ""));
              onOpenChange(false);
            }}
          >
            Save
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}