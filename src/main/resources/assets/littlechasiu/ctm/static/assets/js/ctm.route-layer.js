/**
 * Draws the route of the currently selected train on top of the map.
 *
 * This deliberately sits outside LayerManager: LayerManager's overlays are
 * driven by the server's `layers` config, and the route is a transient
 * selection rather than a configurable layer.
 */
class RouteManager {
  constructor(map, layerManager) {
    this.map = map
    this.lmgr = layerManager
    this.layer = L.layerGroup([]).addTo(map)
    this.trains = new Map()
    this.selectedId = null
    this._listeners = []

    map.on("baselayerchange", () => this.redraw())
  }

  onChange(fn) {
    this._listeners.push(fn)
  }

  _notify() {
    this._listeners.forEach((fn) => fn(this.selectedId))
  }

  update(trains) {
    this.trains.clear()
    trains.forEach((t) => this.trains.set(t.id, t))

    // A selected train that has been disassembled or has left the world stops
    // being selected rather than leaving a stale route on the map.
    if (this.selectedId !== null && !this.trains.has(this.selectedId)) {
      this.selectedId = null
      this._notify()
    }
    this.redraw()
  }

  isSelected(id) {
    return this.selectedId === id
  }

  select(id) {
    if (this.selectedId === id) return
    this.selectedId = id
    this.redraw()
    this._notify()
  }

  toggle(id) {
    this.selectedId = this.selectedId === id ? null : id
    this.redraw()
    this._notify()
  }

  clear() {
    if (this.selectedId === null) return
    this.selectedId = null
    this.redraw()
    this._notify()
  }

  selectedTrain() {
    return this.selectedId === null ? null : this.trains.get(this.selectedId)
  }

  redraw() {
    this.layer.clearLayers()
    document.body.classList.toggle("ctm-route-active", this.selectedId !== null)
    if (this.selectedId === null) return

    const train = this.trains.get(this.selectedId)
    if (!train || !train.route) return

    const dimension = this.lmgr.currentDimension

    train.route.forEach((leg) => {
      leg.edges.forEach((edge) => {
        if (edge.dimension !== dimension) return

        const path = edge.path
        const options = {
          className: "route-leg",
          interactive: false,
          pane: "routes",
        }

        if (path.length === 4) {
          L.curve(
            ["M", xz(path[0]), "C", xz(path[1]), xz(path[2]), xz(path[3])],
            options
          ).addTo(this.layer)
        } else if (path.length === 2) {
          L.polyline([xz(path[0]), xz(path[1])], options).addTo(this.layer)
        }
      })
    })
  }
}
