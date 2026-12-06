"use client";

import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useAuth } from "../lib/keycloak-auth";

// The on-demand operations of the settings (face inference, face and photo clustering - backend
// OperationsRunner). While one runs, the backend publishes an "operation" SSE event about once a
// second, which LiveEventsProvider turns into a refetch of this query : the refetchInterval is only
// a fallback for a dropped SSE connection.
export function useOperations() {
  const { api } = useAuth();
  const queryClient = useQueryClient();

  const query = useQuery({
    queryKey: ["operations"],
    queryFn: () => api.operationList(),
    refetchInterval: (q) => (q.state.data?.some((op) => op.running) ? 10_000 : false),
  });

  const invalidate = () => queryClient.invalidateQueries({ queryKey: ["operations"] });

  const startMutation = useMutation({ mutationFn: (kind: string) => api.operationStart(kind), onSettled: invalidate });
  const stopMutation = useMutation({ mutationFn: (kind: string) => api.operationStop(kind), onSettled: invalidate });

  return {
    operations: query.data,
    unreachable: !!query.error,
    start: startMutation.mutateAsync,
    starting: startMutation.isPending,
    stop: stopMutation.mutateAsync,
    stopping: stopMutation.isPending,
  };
}
