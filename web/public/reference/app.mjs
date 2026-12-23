// Preserve links shared before the reference pages moved into Vue.
const isCallback = location.pathname === '/auth/orcid/callback' ||
  (!location.hash && new URLSearchParams(location.search).has('state'))
const previous = location.hash.slice(1)
const route = isCallback ? '/orcid-callback' + location.search :
  previous.startsWith('/') && !previous.startsWith('//') ? previous : '/search'

if (location.pathname === '/') {
  document.querySelector('main p').textContent = 'Build the Vue application from the web directory to start the research portal.'
} else {
  location.replace('/#' + route)
}
