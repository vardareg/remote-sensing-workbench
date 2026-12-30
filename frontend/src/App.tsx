import { NavigationGuard, useNavigation } from './workspace/navigation'
import { WorkspaceShell } from './workspace/WorkspaceShell'
import './app.css'

export default function App() {
  const { route, guard } = useNavigation()
  return <NavigationGuard.Provider value={guard}>
    <WorkspaceShell route={route} />
  </NavigationGuard.Provider>
}
