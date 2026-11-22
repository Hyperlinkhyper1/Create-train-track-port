const CTM_LOCAL_GROUPS_KEY = "ctm.combinedStations"

/**
 * Station groups are matched with the same glob syntax Create uses for its own
 * station summary displays, so "Harbor *" behaves the same here as in-game.
 */
function ctmGlobToRegex(pattern) {
  const escaped = pattern.replace(/[.+^${}()|[\]\\]/g, "\\$&")
  return new RegExp("^" + escaped.replace(/\*/g, ".*").replace(/\?/g, ".") + "$", "i")
}

function ctmMatchesAny(name, patterns) {
  return patterns.some((p) => ctmGlobToRegex(p).test(name))
}

/** Create counts down in ticks; 20 ticks is one second. */
function ctmFormatEta(ticks) {
  const seconds = Math.max(0, Math.round(ticks / 20))
  if (seconds >= 60) return `${Math.floor(seconds / 60)} MIN`
  return `${seconds}s`
}

function ctmLoadLocalGroups() {
  try {
    const raw = window.localStorage.getItem(CTM_LOCAL_GROUPS_KEY)
    const parsed = raw ? JSON.parse(raw) : {}
    return parsed && typeof parsed === "object" ? parsed : {}
  } catch (e) {
    return {}
  }
}

function ctmSaveLocalGroups(groups) {
  try {
    window.localStorage.setItem(CTM_LOCAL_GROUPS_KEY, JSON.stringify(groups))
  } catch (e) {
    // Private browsing or a full quota: groups stay for this session only.
  }
}

L.Control.Timetable = L.Control.extend({
  options: {
    position: "topright",
    manager: null,
  },

  initialize(opts) {
    L.Util.setOptions(this, opts)
  },

  onAdd(map) {
    this._map = map

    const container = (this._container = L.DomUtil.create(
      "div",
      "leaflet-control leaflet-control-ctm leaflet-control-timetable"
    ))
    container.setAttribute("aria-haspopup", true)
    L.DomEvent.disableClickPropagation(container)
    L.DomEvent.disableScrollPropagation(container)

    const btn = (this._button = L.DomUtil.create(
      "a",
      "leaflet-control-timetable-toggle leaflet-control-toggle",
      container
    ))
    btn.href = "#"
    btn.title = "Timetables"
    btn.role = "button"
    // Icon-only control, so the accessible name has to come from an attribute.
    btn.setAttribute("aria-label", "Timetables")
    btn.setAttribute("aria-expanded", "false")
    L.DomEvent.on(
      btn,
      {
        click(e) {
          L.DomEvent.preventDefault(e)
          this.toggle()
        },
        keydown(e) {
          if (e.code === "Enter") this.toggle()
        },
      },
      this
    )

    this._body = L.DomUtil.create("section", "leaflet-control-body ctm-timetable", container)
    this.options.manager.attach(this._body, this)

    return container
  },

  isOpen() {
    return this._container.classList.contains("leaflet-control-expanded")
  },

  toggle() {
    if (this.isOpen()) this.close()
    else this.open()
  },

  open() {
    this._container.classList.add("leaflet-control-expanded")
    this._button.setAttribute("aria-expanded", "true")
    // Keep the panel inside the viewport the way the list controls do.
    const available = this._map.getSize().y - (this._container.offsetTop + 60)
    this._body.style.maxHeight = `${Math.max(200, available)}px`
    this.options.manager.render()
  },

  close() {
    this._container.classList.remove("leaflet-control-expanded")
    this._button.setAttribute("aria-expanded", "false")
    this.options.manager.closeEditor()
  },
})

L.control.timetable = (opts) => new L.Control.Timetable(opts)

/**
 * Owns departure board state and renders it in the style of Create's in-game
 * station display boards.
 */
class TimetableManager {
  constructor(map, options = {}) {
    this.map = map
    this.onTrainSelect = options.onTrainSelect || (() => {})

    this.boards = new Map()
    this.receivedAt = Date.now()
    this.serverGroups = {}
    this.localGroups = ctmLoadLocalGroups()
    this.stations = []
    this.query = ""
    this.editorOpen = false

    this.control = L.control.timetable({ manager: this }).addTo(map)

    // The server refreshes predictions every 5s; ticking locally keeps the
    // countdown smooth instead of jumping in five-second steps.
    this._timer = setInterval(() => this.tick(), 500)
  }

  setServerGroups(groups) {
    this.serverGroups = groups || {}
    this.render()
  }

  setStations(stations) {
    this.stations = Array.from(new Set(stations.map((s) => s.name))).sort()
    if (this.editorOpen) this.renderEditor()
  }

  update({ boards }) {
    this.boards.clear()
    boards.forEach((b) => this.boards.set(b.station, b.entries))
    this.receivedAt = Date.now()
    this.render()
  }

  /** Ticks elapsed since the last server update. */
  _elapsedTicks() {
    return ((Date.now() - this.receivedAt) / 1000) * 20
  }

  attach(body, control) {
    this.body = body
    this.control = control

    const header = L.DomUtil.create("div", "ctm-timetable-header", body)
    const title = L.DomUtil.create("span", "ctm-timetable-title", header)
    title.textContent = "Timetables"

    const combine = L.DomUtil.create("button", "ctm-timetable-btn", header)
    combine.type = "button"
    combine.textContent = "Combine"
    combine.title = "Create a combined station"
    combine.addEventListener("click", () => this.toggleEditor())

    const close = L.DomUtil.create("button", "ctm-timetable-btn ctm-timetable-close", header)
    close.type = "button"
    close.textContent = "✕"
    close.title = "Close"
    close.setAttribute("aria-label", "Close timetables")
    close.addEventListener("click", () => control.close())

    const search = L.DomUtil.create("input", "ctm-timetable-search", body)
    search.type = "search"
    search.placeholder = "Search stations…"
    search.addEventListener("input", (e) => {
      this.query = e.target.value.trim()
      this.renderBoards()
    })

    this.editor = L.DomUtil.create("div", "ctm-timetable-editor", body)
    this.editor.style.display = "none"

    this.list = L.DomUtil.create("div", "ctm-timetable-list", body)
  }

  toggleEditor() {
    this.editorOpen = !this.editorOpen
    this.editor.style.display = this.editorOpen ? "block" : "none"
    if (this.editorOpen) this.renderEditor()
  }

  closeEditor() {
    this.editorOpen = false
    if (this.editor) this.editor.style.display = "none"
  }

  renderEditor() {
    const editor = this.editor
    editor.replaceChildren()

    const label = L.DomUtil.create("div", "ctm-editor-label", editor)
    label.textContent = "New combined station"

    // Visible labels rather than placeholder-only: a placeholder disappears as
    // soon as you type, leaving the field unlabelled.
    const nameLabel = L.DomUtil.create("label", "ctm-editor-field-label", editor)
    nameLabel.textContent = "Group name"
    nameLabel.htmlFor = "ctm-group-name"

    const name = L.DomUtil.create("input", "ctm-editor-name", editor)
    name.type = "text"
    name.id = "ctm-group-name"
    name.placeholder = "e.g. Centraal Station"

    const filterLabel = L.DomUtil.create("label", "ctm-editor-field-label", editor)
    filterLabel.textContent = "Stations in this group"
    filterLabel.htmlFor = "ctm-group-filter"

    const filter = L.DomUtil.create("input", "ctm-editor-filter", editor)
    filter.type = "search"
    filter.id = "ctm-group-filter"
    filter.placeholder = "Filter stations…"

    const picker = L.DomUtil.create("div", "ctm-editor-picker", editor)
    const chosen = new Set()

    const paint = () => {
      picker.replaceChildren()
      const q = filter.value.trim().toLowerCase()
      this.stations
        .filter((s) => !q || s.toLowerCase().includes(q))
        .forEach((station) => {
          const row = L.DomUtil.create("label", "ctm-editor-option", picker)
          const box = L.DomUtil.create("input", "", row)
          box.type = "checkbox"
          box.checked = chosen.has(station)
          box.addEventListener("change", () => {
            if (box.checked) chosen.add(station)
            else chosen.delete(station)
          })
          const text = L.DomUtil.create("span", "", row)
          text.textContent = station
        })

      if (!picker.children.length) {
        const empty = L.DomUtil.create("div", "ctm-editor-empty", picker)
        empty.textContent = "No stations match."
      }
    }

    filter.addEventListener("input", paint)
    paint()

    const actions = L.DomUtil.create("div", "ctm-editor-actions", editor)
    const save = L.DomUtil.create("button", "ctm-timetable-btn", actions)
    save.type = "button"
    save.textContent = "Save"
    const cancel = L.DomUtil.create("button", "ctm-timetable-btn", actions)
    cancel.type = "button"
    cancel.textContent = "Cancel"

    const error = L.DomUtil.create("div", "ctm-editor-error", actions)
    // Announce validation failures to screen readers as they happen.
    error.setAttribute("role", "alert")

    save.addEventListener("click", () => {
      const groupName = name.value.trim()
      if (!groupName) {
        error.textContent = "Give the group a name."
        return
      }
      if (!chosen.size) {
        error.textContent = "Pick at least one station."
        return
      }
      if (this.serverGroups[groupName]) {
        error.textContent = "A shared group already uses that name."
        return
      }
      this.localGroups[groupName] = Array.from(chosen)
      ctmSaveLocalGroups(this.localGroups)
      this.closeEditor()
      this.render()
    })

    cancel.addEventListener("click", () => this.closeEditor())
  }

  deleteLocalGroup(name) {
    delete this.localGroups[name]
    ctmSaveLocalGroups(this.localGroups)
    this.render()
  }

  /** All entries for a set of glob patterns, merged and sorted by arrival. */
  _entriesFor(patterns) {
    const out = []
    this.boards.forEach((entries, station) => {
      if (ctmMatchesAny(station, patterns)) {
        entries.forEach((e) => out.push(Object.assign({ station }, e)))
      }
    })
    return out.sort((a, b) => a.ticks - b.ticks)
  }

  render() {
    if (!this.list) return
    this.renderBoards()
  }

  renderBoards() {
    const list = this.list
    list.replaceChildren()

    const q = this.query.toLowerCase()
    const sections = []

    Object.entries(this.serverGroups).forEach(([name, patterns]) => {
      if (q && !name.toLowerCase().includes(q)) return
      sections.push({ name, patterns, kind: "shared" })
    })

    Object.entries(this.localGroups).forEach(([name, stations]) => {
      if (q && !name.toLowerCase().includes(q)) return
      sections.push({ name, patterns: stations, kind: "local" })
    })

    if (!sections.length) {
      const empty = L.DomUtil.create("div", "ctm-board-empty", list)
      empty.textContent = q
        ? "No combined stations match."
        : "No combined stations yet. Use Combine to create one."
      return
    }

    sections.forEach((section) => list.appendChild(this._renderBoard(section)))
    this.tick()
  }

  _renderBoard({ name, patterns, kind }) {
    const board = L.DomUtil.create("div", `ctm-board ctm-board-${kind}`)

    const title = L.DomUtil.create("div", "ctm-board-title", board)
    const titleText = L.DomUtil.create("span", "", title)
    titleText.textContent = name

    const tag = L.DomUtil.create("span", "ctm-board-tag", title)
    tag.textContent = kind === "shared" ? "shared" : "combined"

    if (kind === "local") {
      const del = L.DomUtil.create("button", "ctm-board-delete", title)
      del.type = "button"
      del.textContent = "✕"
      del.title = `Remove "${name}"`
      del.setAttribute("aria-label", `Remove combined station ${name}`)
      del.addEventListener("click", () => this.deleteLocalGroup(name))
    }

    const head = L.DomUtil.create("div", "ctm-board-head", board)
    const columns = ["STATION", "LIJN", "NAAR", "TIJD"]
    columns.forEach((h) => {
      const cell = L.DomUtil.create("span", "", head)
      cell.textContent = h
    })

    const entries = this._entriesFor(patterns)
    if (!entries.length) {
      const none = L.DomUtil.create("div", "ctm-board-none", board)
      none.textContent = "—"
      return board
    }

    entries.forEach((entry) => {
      // A button rather than a div so the row is reachable and activatable
      // from the keyboard, not just by mouse.
      const row = L.DomUtil.create(
        "button",
        "ctm-board-row" + (entry.estimated ? " estimated" : ""),
        board
      )
      row.type = "button"
      row.dataset.ticks = entry.ticks
      row.dataset.trainId = entry.trainId

      const stationCell = L.DomUtil.create("span", "ctm-board-station", row)
      stationCell.textContent = entry.station

      const line = L.DomUtil.create("span", "ctm-board-line", row)
      line.textContent = entry.train

      const to = L.DomUtil.create("span", "ctm-board-dest", row)
      to.textContent = entry.destination

      const time = L.DomUtil.create("span", "ctm-board-time", row)
      time.textContent = (entry.estimated ? "~" : "") + ctmFormatEta(entry.ticks)

      row.title = `${entry.train} → ${entry.destination} (platform: ${entry.station})`
      row.addEventListener("click", () => this.onTrainSelect(entry.trainId))
    })

    return board
  }

  /** Re-times the visible rows between server updates. */
  tick() {
    if (!this.list || !this.control.isOpen()) return
    const elapsed = this._elapsedTicks()

    this.list.querySelectorAll(".ctm-board-row").forEach((row) => {
      const base = parseFloat(row.dataset.ticks)
      if (Number.isNaN(base)) return
      const estimated = row.classList.contains("estimated")
      const time = row.querySelector(".ctm-board-time")
      if (time) {
        time.textContent = (estimated ? "~" : "") + ctmFormatEta(base - elapsed)
      }
    })
  }
}
