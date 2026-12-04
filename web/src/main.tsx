import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import '@fontsource-variable/inter'
import './index.css'
import App from './App.tsx'
import AdminPage from './pages/AdminPage.tsx'

const queryClient = new QueryClient({
  defaultOptions: { queries: { retry: 1, refetchOnWindowFocus: false } },
})

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <QueryClientProvider client={queryClient}>
      {/* two pages, no router dependency: /admin is the operator page, everything else the feed */}
      {window.location.pathname.startsWith('/admin') ? <AdminPage /> : <App />}
    </QueryClientProvider>
  </StrictMode>,
)
