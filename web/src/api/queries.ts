import { keepPreviousData, useInfiniteQuery, useMutation, useQuery, useQueryClient, type InfiniteData } from '@tanstack/react-query'
import {
  createSavedSearch,
  deleteSavedSearch,
  facetSearch,
  getJob,
  listSavedSearches,
  searchJobs,
  setJobStatus,
  updateSavedSearch,
} from './client'
import type { SavedSearch, SavedSearchInput } from '@/lib/savedSearch'
import type { JobDetail, SearchResult, UserStatus } from './types'

export const PAGE_SIZE = 30

export function useJobs(params: URLSearchParams) {
  const key = params.toString()
  return useInfiniteQuery({
    queryKey: ['jobs', key],
    queryFn: ({ pageParam, signal }) => searchJobs(params, pageParam, PAGE_SIZE, signal),
    initialPageParam: 1,
    getNextPageParam: (last) => (last.page < last.totalPages && last.page * last.size < 10_000 ? last.page + 1 : undefined),
    // Keep showing the previous results and counts while a new search loads: no flashing empty list.
    placeholderData: keepPreviousData,
    staleTime: 30_000,
  })
}

export function useFacetSearch(facet: string, facetQuery: string, params: URLSearchParams, enabled: boolean) {
  return useQuery({
    queryKey: ['facet', facet, facetQuery, params.toString()],
    queryFn: ({ signal }) => facetSearch(facet, facetQuery, params, signal),
    enabled,
    placeholderData: keepPreviousData,
    staleTime: 30_000,
  })
}

export function useJob(id: number | null) {
  return useQuery({
    queryKey: ['job', id],
    queryFn: ({ signal }) => getJob(id!, signal),
    enabled: id != null,
    staleTime: 60_000,
  })
}

type JobsData = InfiniteData<SearchResult, number>

/**
 * Save / Applied / Hide with an optimistic update: every cached list and the detail show the new status at
 * once (the feed then filters by tab), and roll back if the request fails.
 */
export function useSetStatus() {
  const qc = useQueryClient()
  return useMutation({
    mutationFn: ({ id, status }: { id: number; status: UserStatus | null }) => setJobStatus(id, status),
    onMutate: async ({ id, status }) => {
      await qc.cancelQueries({ queryKey: ['jobs'] })
      const lists = qc.getQueriesData<JobsData>({ queryKey: ['jobs'] })
      const detail = qc.getQueryData<JobDetail>(['job', id])
      qc.setQueriesData<JobsData>({ queryKey: ['jobs'] }, (data) =>
        data && {
          ...data,
          pages: data.pages.map((p) => ({
            ...p,
            hits: p.hits.map((h) => (h.id === id ? { ...h, userStatus: status } : h)),
          })),
        },
      )
      if (detail) qc.setQueryData<JobDetail>(['job', id], { ...detail, userStatus: status })
      return { lists, detail }
    },
    onError: (_e, { id }, ctx) => {
      ctx?.lists.forEach(([key, data]) => qc.setQueryData(key, data))
      if (ctx?.detail) qc.setQueryData(['job', id], ctx.detail)
    },
    onSettled: () => {
      // Tab contents and counts change: refresh in the background (cards already show the new state).
      qc.invalidateQueries({ queryKey: ['jobs'], refetchType: 'none' })
    },
  })
}

// ------------------------------------------------------------------ saved searches

export function useSavedSearches() {
  return useQuery({ queryKey: ['saved-searches'], queryFn: listSavedSearches, staleTime: 60_000 })
}

export function useSavedSearchMutations() {
  const qc = useQueryClient()
  const done = () => qc.invalidateQueries({ queryKey: ['saved-searches'] })
  return {
    create: useMutation({ mutationFn: createSavedSearch, onSuccess: done }),
    update: useMutation({
      mutationFn: ({ id, ...s }: SavedSearchInput & { id: number }) => updateSavedSearch(id, s),
      // the alert toggle flips at once; a failure puts it back
      onMutate: async (s) => {
        await qc.cancelQueries({ queryKey: ['saved-searches'] })
        const before = qc.getQueryData<SavedSearch[]>(['saved-searches'])
        qc.setQueryData<SavedSearch[]>(['saved-searches'], (all) => all?.map((x) => (x.id === s.id ? { ...x, ...s } : x)))
        return { before }
      },
      onError: (_e, _s, ctx) => qc.setQueryData(['saved-searches'], ctx?.before),
      onSettled: done,
    }),
    remove: useMutation({ mutationFn: deleteSavedSearch, onSuccess: done }),
  }
}
