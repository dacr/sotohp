"use client";

import { useMemo } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useAuth } from "../lib/keycloak-auth";
import type { Asset, Portfolio, PortfolioCreate, PortfolioUpdate } from "../lib/api-client";

export function usePortfolios() {
  const { api } = useAuth();
  return useQuery({
    queryKey: ["portfolios"],
    queryFn: async () => {
      const portfolios = await api.listPortfolios();
      return [...portfolios].sort((a, b) => (a.name || "").localeCompare(b.name || ""));
    },
  });
}

// Which portfolios each original belongs to, keyed by originalId, built from the portfolio
// list (it carries every asset). Shares the ["portfolios"] cache, so it follows live events.
export function usePortfoliosByOriginal(): Map<string, Portfolio[]> {
  const { data: portfolios } = usePortfolios();
  return useMemo(() => {
    const byOriginal = new Map<string, Portfolio[]>();
    for (const portfolio of portfolios ?? []) {
      for (const asset of portfolio.assets ?? []) {
        const holders = byOriginal.get(asset.originalId);
        if (!holders) byOriginal.set(asset.originalId, [portfolio]);
        else if (!holders.includes(portfolio)) holders.push(portfolio);
      }
    }
    return byOriginal;
  }, [portfolios]);
}

export function usePortfolio(portfolioId: string | null) {
  const { api } = useAuth();
  return useQuery({
    queryKey: ["portfolio", portfolioId],
    queryFn: () => api.getPortfolio(portfolioId!),
    enabled: !!portfolioId,
  });
}

function useInvalidatePortfolios() {
  const qc = useQueryClient();
  return (portfolioId?: string) => {
    qc.invalidateQueries({ queryKey: ["portfolios"] });
    if (portfolioId) qc.invalidateQueries({ queryKey: ["portfolio", portfolioId] });
  };
}

export function useCreatePortfolio() {
  const { api } = useAuth();
  const invalidate = useInvalidatePortfolios();
  return useMutation({
    mutationFn: (body: PortfolioCreate) => api.createPortfolio(body),
    onSuccess: () => invalidate(),
  });
}

export function useUpdatePortfolio() {
  const { api } = useAuth();
  const invalidate = useInvalidatePortfolios();
  return useMutation({
    mutationFn: ({ id, body }: { id: string; body: PortfolioUpdate }) => api.updatePortfolio(id, body),
    onSuccess: (_data, { id }) => invalidate(id),
  });
}

export function useDeletePortfolio() {
  const { api } = useAuth();
  const invalidate = useInvalidatePortfolios();
  return useMutation({
    mutationFn: (id: string) => api.deletePortfolio(id),
    onSuccess: () => invalidate(),
  });
}

export function useAddPortfolioAsset() {
  const { api } = useAuth();
  const invalidate = useInvalidatePortfolios();
  return useMutation({
    mutationFn: ({ portfolioId, asset }: { portfolioId: string; asset: Asset }) => api.addPortfolioAsset(portfolioId, asset),
    onSuccess: (_data, { portfolioId }) => invalidate(portfolioId),
  });
}

export function useUpdatePortfolioAsset() {
  const { api } = useAuth();
  const invalidate = useInvalidatePortfolios();
  return useMutation({
    mutationFn: ({ portfolioId, oldAsset, newAsset }: { portfolioId: string; oldAsset: Asset; newAsset: Asset }) => api.updatePortfolioAsset(portfolioId, oldAsset, newAsset),
    onSuccess: (_data, { portfolioId }) => invalidate(portfolioId),
  });
}

export function useRemovePortfolioAsset() {
  const { api } = useAuth();
  const invalidate = useInvalidatePortfolios();
  return useMutation({
    mutationFn: ({ portfolioId, asset }: { portfolioId: string; asset: Asset }) => api.removePortfolioAsset(portfolioId, asset),
    onSuccess: (_data, { portfolioId }) => invalidate(portfolioId),
  });
}

// The erahs album of a portfolio. Its status follows the "erahs" live events (lib/live-events.tsx).
export function usePortfolioErahs(portfolioId: string | null) {
  const { api } = useAuth();
  return useQuery({
    queryKey: ["portfolioErahs", portfolioId],
    queryFn: () => api.getPortfolioErahs(portfolioId!),
    enabled: !!portfolioId,
  });
}

export function usePortfolioErahsAction() {
  const { api } = useAuth();
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ portfolioId, action }: { portfolioId: string; action: "publish" | "sync" | "remove" }): Promise<void> => {
      if (action === "publish") await api.publishPortfolioErahs(portfolioId);
      else if (action === "sync") await api.syncPortfolioErahs(portfolioId);
      else await api.removePortfolioErahs(portfolioId);
    },
    onSuccess: (_data, { portfolioId }) => qc.invalidateQueries({ queryKey: ["portfolioErahs", portfolioId] }),
  });
}
