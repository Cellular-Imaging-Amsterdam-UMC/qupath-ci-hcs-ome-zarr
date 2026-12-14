import javafx.scene.input.MouseEvent
import javafx.scene.input.MouseButton
import javafx.scene.input.ScrollEvent
import javafx.scene.input.PickResult
import javafx.event.Event
import com.google.gson.Gson
import javafx.application.Platform
import javafx.scene.control.*
import javafx.scene.image.ImageView
import javafx.stage.Stage
import javafx.stage.Window
import qupath.lib.gui.QuPathGUI
import qupath.lib.gui.prefs.PathPrefs
import qupath.lib.projects.Projects
import qupath.lib.images.ImageData.ImageType
import qupath.lib.objects.PathCellObject
import java.awt.image.BufferedImage
import java.net.http.*
import java.nio.file.*
import java.util.concurrent.*

def root = Path.of(System.getenv('CI_HCS_TEST'))
def small = Path.of(System.getenv('CI_HCS_SMALL'))
def labeled = Path.of(System.getenv('CI_HCS_LABELED'))
def fixture = Path.of(System.getenv('CI_HCS_FIXTURE'))
PathPrefs.userPathProperty().set(root.resolve('profile').toString())
PathPrefs.imageTypeSettingProperty().set(PathPrefs.ImageTypeSetting.PROMPT)

def onFx = { Closure action ->
    def task = new FutureTask(action as Callable)
    Platform.runLater(task)
    task.get(35, TimeUnit.SECONDS)
}
def waitFor = { String why, Closure check ->
    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(65)
    def value
    while (!(value = check()) && System.nanoTime() < until) Thread.sleep(100)
    assert value : why
    value
}
def dialog = { title ->
    waitFor(title) { onFx { Window.windows.find { it instanceof Stage && it.showing && it.title == title } } }
}
def control = { owner, css, text -> owner.lookupAll(css).find { it.text == text } }
def startup = new FutureTask({
    Platform.setImplicitExit(false)
    QuPathGUI.createInstance(new Stage())
} as Callable)
Platform.startup(startup)
try {
    def gui = startup.get(35, TimeUnit.SECONDS)
    def project = Projects.createProject(Files.createTempDirectory(root, 'desktop-project-').toFile(), BufferedImage.class)
    project.syncChanges()
    def gson = new Gson()
    def workflows = Files.createDirectory(project.path.parent.resolve('ci-workflows'))
    Files.writeString(workflows.resolve('HCS test.json'), gson.toJson([
        version: 1,
        steps: [[id:'plate',kind:'HCS_PLATE',x:20,y:80,settings:[:]],
                [id:'check',kind:'IMAGE_CHECK',x:340,y:80,
                 settings:[calibration:true,channels:['dapi'],saturation:false,maxPercent:100,onFailure:'STOP']],
                [id:'measure',kind:'MEASURE_OBJECTS',x:340,y:320,
                 settings:[objectType:'CELLS',shapeFeatures:['AREA'],intensityStatistics:[]]],
                [id:'qcraw',kind:'HCS_PLATE_QUALITY',x:670,y:80,settings:[:]],
                [id:'qcobjects',kind:'HCS_PLATE_QUALITY',x:670,y:320,settings:[:]]],
        links: [[source:'plate',target:'check',port:'IMAGES'], [source:'plate',target:'measure',port:'OBJECTS'],
                [source:'plate',target:'qcraw',port:'IMAGES'], [source:'plate',target:'qcobjects',port:'IMAGES'],
                [source:'plate',target:'qcobjects',port:'OBJECTS']]
    ]))
    def plates = onFx {
        gui.setProject(project)
        gui.stage.show()
        def tabs = gui.analysisTabPane.tabs
        def tab = tabs.find { it.text == 'Plates' }
        assert tab?.graphic
        assert tabs[tabs.indexOf(tab)-1].text == 'Project'
        assert tabs[tabs.indexOf(tab)+1].text == 'Image'
        gui.analysisTabPane.selectionModel.select(tab)
        tab.content
    }
    onFx {
        plates.applyCss()
        plates.layout()
        def zarr = control(plates, '.button', 'Open OME-Zarr')
        def pico = control(plates, '.button', 'Open PICO experiment.db')
        def map = control(plates, '.button', 'Plate map…')
        assert zarr && pico && map && zarr.visible && pico.visible
        def zarrBounds = zarr.localToScene(zarr.boundsInLocal)
        def picoBounds = pico.localToScene(pico.boundsInLocal)
        def mapBounds = map.localToScene(map.boundsInLocal)
        assert Math.abs(zarrBounds.minY - picoBounds.minY) < 1
        assert zarrBounds.maxX <= picoBounds.minX
        assert Math.abs(zarr.width - pico.width) <= 2
        assert Math.abs(zarrBounds.minX - plates.localToScene(plates.insets.left, 0).x) <= 2
        assert Math.abs(picoBounds.maxX - plates.localToScene(plates.width - plates.insets.right, 0).x) <= 2
        assert mapBounds.minY >= Math.max(zarrBounds.maxY, picoBounds.maxY)
        assert zarr.lookup('.text').text == 'Open OME-Zarr'
        assert pico.lookup('.text').text == 'Open PICO experiment.db'
        def extension = gui.getMenu('Extensions>CI HCS', false)
        assert extension.items*.text == ['Open OME-Zarr', 'Open PICO experiment.db', 'Open Incucyte', 'HCS Plate Quality…']
        javax.imageio.ImageIO.write(javafx.embed.swing.SwingFXUtils.fromFXImage(plates.snapshot(null, null), null),
                'png', root.resolve('hcs-open-layout.png').toFile())
    }
    def openOverview = { String expected, int wells ->
        onFx { control(plates, '.button', 'Plate overview').fire() }
        def map = dialog('HCS Plate map')
        onFx {
            map.scene.root.applyCss()
            def tabs = map.scene.lookup('.tab-pane')
            def tab = tabs.tabs.find { it.id == 'ci-hcs-overview-tab' }
            assert tab
            assert tabs.selectionModel.selectedItem == tab
            assert map.scene.lookup('#ci-hcs-overview-mode').value.toString() == expected
        }
        waitFor("plate overview has $wells wells") {
            onFx { map.scene.lookup('#ci-hcs-overview-status').text == "$wells wells loaded" }
        }
        map
    }
    def overviewGeometry = { map ->
        def grid = map.scene.lookup('#ci-hcs-overview-grid')
        def scroll = map.scene.lookup('#ci-hcs-overview-scroll')
        def viewport = scroll.lookup('.viewport')
        def plateBounds = grid.localToScene(grid.layoutBounds)
        def viewBounds = viewport.localToScene(viewport.layoutBounds)
        [grid: plateBounds, view: viewBounds, scale: grid.transforms.first().x,
         fits: plateBounds.minX >= viewBounds.minX - 2 && plateBounds.maxX <= viewBounds.maxX + 2
             && plateBounds.minY >= viewBounds.minY - 2 && plateBounds.maxY <= viewBounds.maxY + 2]
    }
    def checkOverviewZoom = { map, boolean dense ->
        def initial = onFx {
            def display = javafx.stage.Screen.getScreensForRectangle(
                gui.stage.x + gui.stage.width / 2, gui.stage.y + gui.stage.height / 2, 1, 1)
            def visual = (display.empty ? javafx.stage.Screen.primary : display.first()).visualBounds
            assert map.x >= visual.minX - 1 && map.y >= visual.minY - 1
            assert map.x + map.width <= visual.maxX + 1 && map.y + map.height <= visual.maxY + 1
            assert map.width >= Math.min((dense ? 1160 : 970) * 1.4, visual.width - 24) - 3
            assert map.height >= Math.min((dense ? 870 : 740) * 1.4, visual.height - 48) - 3
            def size = overviewGeometry(map)
            assert size.fits && size.scale > 0
            [width: map.width, height: map.height, scale: size.scale]
        }
        onFx {
            map.width = Math.min(650, initial.width * 0.8)
            map.height = Math.min(500, initial.height * 0.8)
        }
        def shrunk = waitFor('plate fits smaller window') {
            onFx {
                def geometry = overviewGeometry(map)
                geometry.fits && geometry.scale < initial.scale ? geometry : null
            }
        }
        def anchor = onFx {
            def grid = map.scene.lookup('#ci-hcs-overview-grid')
            def scroll = map.scene.lookup('#ci-hcs-overview-scroll')
            def view = scroll.lookup('.viewport')
            def point = view.localToScene(view.width * 0.54, view.height * 0.44)
            def local = grid.sceneToLocal(point)
            def event = new ScrollEvent(ScrollEvent.SCROLL, point.x, point.y, point.x, point.y,
                    false, false, false, false, false, false, 0d, 40d, 0d, 40d,
                    ScrollEvent.HorizontalTextScrollUnits.NONE, 0d, ScrollEvent.VerticalTextScrollUnits.NONE,
                    0d, 0, new PickResult(view, point.x, point.y))
            Event.fireEvent(view, event)
            [local: local, scene: point]
        }
        onFx {
            def grid = map.scene.lookup('#ci-hcs-overview-grid')
            assert overviewGeometry(map).scale > shrunk.scale * 1.2
            assert grid.localToScene(anchor.local).distance(anchor.scene) < 6
        }
        onFx { 2.times { map.scene.lookup('#ci-hcs-overview-zoom-in').fire() } }
        waitFor('zoom shows a larger plate') {
            onFx {
                def geometry = overviewGeometry(map)
                geometry.scale > shrunk.scale * 1.9 && !geometry.fits
            }
        }
        def fixedPoint = onFx {
            def scroll = map.scene.lookup('#ci-hcs-overview-scroll')
            def view = scroll.lookup('.viewport')
            def grid = map.scene.lookup('#ci-hcs-overview-grid')
            def point = view.localToScene(view.width * 0.52, view.height * 0.54)
            [scene: point, plate: grid.sceneToLocal(point)]
        }
        12.times { tick ->
            onFx {
                def view = map.scene.lookup('#ci-hcs-overview-scroll').lookup('.viewport')
                def point = fixedPoint.scene
                double delta = tick % 2 == 0 ? 40d : -40d
                Event.fireEvent(view, new ScrollEvent(ScrollEvent.SCROLL, point.x, point.y, point.x, point.y,
                        false, false, false, false, false, false, 0d, delta, 0d, delta,
                        ScrollEvent.HorizontalTextScrollUnits.NONE, 0d, ScrollEvent.VerticalTextScrollUnits.NONE,
                        0d, 0, new PickResult(view, point.x, point.y)))
            }
            Thread.sleep(25)
            onFx {
                def grid = map.scene.lookup('#ci-hcs-overview-grid')
                assert grid.localToScene(fixedPoint.plate).distance(fixedPoint.scene) < 3
            }
        }
        onFx {
            def scroll = map.scene.lookup('#ci-hcs-overview-scroll')
            def view = scroll.lookup('.viewport')
            def p = view.localToScene(view.width * 0.52, view.height * 0.55)
            def oldV = scroll.vvalue
            def mouse = { type, x, y, down ->
                Event.fireEvent(view, new MouseEvent(type, x, y, x, y, MouseButton.PRIMARY, 1,
                        false, false, false, false, down, false, false, false, false, false,
                        new PickResult(view, x, y)))
            }
            mouse(MouseEvent.MOUSE_PRESSED, p.x, p.y, true)
            mouse(MouseEvent.MOUSE_DRAGGED, p.x, p.y - 35, true)
            mouse(MouseEvent.MOUSE_RELEASED, p.x, p.y - 35, false)
            assert scroll.vvalue > oldV
        }
        onFx {
            map.scene.lookup('#ci-hcs-overview-zoom-out').fire()
            assert overviewGeometry(map).scale < shrunk.scale * 1.9
            map.scene.lookup('#ci-hcs-overview-fit').fire()
            map.width = initial.width
            map.height = initial.height
        }
        waitFor('Fit plate restores the complete plate') {
            onFx {
                def geometry = overviewGeometry(map)
                geometry.fits && geometry.scale > shrunk.scale
            }
        }
    }
    def imageScale = { viewer ->
        def cal = viewer.imageData.server.pixelCalibration
        [cal.pixelWidthMicrons, cal.pixelHeightMicrons]
    }
    def channel = { viewer, int index ->
        viewer.imageDisplay.availableChannels().find { it instanceof qupath.lib.display.DirectServerChannelInfo && it.channel == index }
    }
    def ranges = { viewer ->
        (0..<viewer.imageData.server.nChannels()).collect {
            def display = channel(viewer, it)
            [display.minDisplay, display.maxDisplay]
        }
    }
    def fullField = { viewer ->
        def server = viewer.imageData.server
        def fit = Math.max(server.width / viewer.view.width, server.height / viewer.view.height)
        assert viewer.downsampleFactor >= fit - 0.02
    }
    def calibration = plates.class.classLoader.loadClass('qupath.ext.cihcs.HcsPlateCalibration')
    def pair = plates.class.classLoader.loadClass('qupath.ext.cihcs.HcsPlateCalibration$PixelSize')
    def pixelSize = pair.getDeclaredConstructor(Double.TYPE, Double.TYPE)
    pixelSize.accessible = true
    def remember = calibration.getDeclaredMethod('remember', Path, pair)
    remember.accessible = true
    remember.invoke(null, labeled.toRealPath(), pixelSize.newInstance(0.345d, 0.345d))
    def plateClass = plates.class.classLoader.loadClass('qupath.ext.cihcs.HcsPlate')
    def readPlate = plateClass.getDeclaredMethod('open', Path)
    readPlate.accessible = true
    def addPlate = plates.class.getDeclaredMethod('installPlate', plateClass, Boolean.TYPE)
    addPlate.accessible = true
    onFx {
        addPlate.invoke(plates, readPlate.invoke(null, labeled), true)
        def tree = plates.lookup('.tree-view') as TreeView
        def row = tree.root.children.first().children.first()
        row.expanded = true
        tree.selectionModel.select(row.children.first())
    }
    def trialOverview = openOverview('One field per well', 24)
    checkOverviewZoom(trialOverview, false)
    onFx {
        def hits = trialOverview.scene.root.lookupAll('.ci-hcs-overview-well').findAll { !it.disabled }
        assert hits.size() == 24
        assert hits.every { it.graphic.children.find { child -> child instanceof ImageView }.image != null }
        javax.imageio.ImageIO.write(javafx.embed.swing.SwingFXUtils.fromFXImage(trialOverview.scene.snapshot(null), null),
                'png', root.resolve('trial5-plate-overview.png').toFile())
        def mode = trialOverview.scene.lookup('#ci-hcs-overview-mode')
        mode.value = mode.items.find { it.toString() == 'All fields' }
    }
    waitFor('all Trial5 fields rendered') {
        onFx {
            trialOverview.scene.lookup('#ci-hcs-overview-status').text == '24 wells loaded' &&
                trialOverview.scene.root.lookupAll('.ci-hcs-overview-well').findAll { !it.disabled }
                    .every { it.graphic.children.find { child -> child instanceof ImageView }.image != null }
        }
    }
    onFx {
        trialOverview.scene.root.lookupAll('.ci-hcs-overview-well').find { it.accessibleText == 'B02' }.fire()
    }
    waitFor('labeled well thumbnails') {
        onFx {
            plates.lookupAll('.ci-hcs-thumb').count { it.graphic instanceof ImageView && it.graphic.image != null } >= 2
        }
    }
    def typeButton = onFx { control(plates, '.button', 'Image type…') }
    Platform.runLater { typeButton.fire() }
    def typeDialog = dialog('HCS plate image type')
    onFx {
        def pane = typeDialog.scene.root
        pane.applyCss()
        pane.lookup('.combo-box').value = ImageType.OTHER
        pane.lookupAll('.button').find { it instanceof Button && it.defaultButton }.fire()
    }
    onFx {
        def thumb = control(plates, '.ci-hcs-thumb', 'Field 0')
        def image = thumb.graphic.image
        assert (0 ..< image.height.toInteger()).any { y ->
            (0 ..< image.width.toInteger()).any { x ->
                def color = image.pixelReader.getColor(x, y)
                color.red != color.green || color.green != color.blue
            }
        }
        thumb.fire()
    }
    def previewField = plates.class.getDeclaredField('inlinePreview')
    previewField.accessible = true
    def previewViewer = {
        def holder = previewField.get(plates)
        if (holder == null) return null
        def method = holder.class.getDeclaredMethod('viewer')
        method.accessible = true
        method.invoke(holder)
    }
    def detachedViewer = onFx { previewViewer() }
    def preview = onFx {
        assert project.imageList.empty && gui.imageData == null
        assert detachedViewer.view.scene.window.is(gui.stage)
        assert gui.stage.scene.lookup('#ci-hcs-inline-preview') != null
        assert detachedViewer.imageData.imageType == ImageType.OTHER
        def button = control(plates, '.button', 'Add to project')
        def imports = control(plates, '.menu-button', 'Import objects')
        assert button && !button.disabled && imports.disabled
        detachedViewer.imageData
    }
    def layer = onFx {
        def show = control(plates, '.check-box', 'Show labels')
        assert show && !show.disabled
        show.fire()
        def cells = control(plates, '.check-box', 'cells')
        assert cells && !cells.disabled
        cells.fire()
        def overlay = detachedViewer.customOverlayLayers.find { it.class.name.contains('HcsLabels') }
        assert overlay
        overlay
    }
    def frame = layer.class.getDeclaredField('rendered')
    frame.accessible = true
    waitFor('segmentation mask rendered by the viewer') {
        onFx {
            def rendered = frame.get(layer)
            if (rendered == null) return false
            def tile = rendered.class.getDeclaredMethod('image')
            tile.accessible = true
            def pixels = tile.invoke(rendered)
            pixels.getRGB(0, 0, pixels.width, pixels.height, null, 0, pixels.width).any { it != 0 }
        }
    }
    onFx {
        javax.imageio.ImageIO.write(javafx.embed.swing.SwingFXUtils.fromFXImage(gui.stage.scene.snapshot(null), null),
                'png', root.resolve('field-preview.png').toFile())
        control(plates, '.button', 'Add to project').fire()
        assert project.imageList.size() == 1 && gui.stage.scene.lookup('#ci-hcs-inline-preview') == null
        assert gui.imageData.is(preview) && project.getEntry(preview) != null
        def imports = control(plates, '.menu-button', 'Import objects')
        assert !imports.disabled
        imports.items.find { it.text?.startsWith('QuPath cells') }.fire()
    }
    waitFor('combined cell import') {
        onFx {
            def cells = preview.hierarchy.detectionObjects
            cells.size() == 552 && cells.every { it instanceof PathCellObject && it.nucleusROI != null }
        }
    }
    onFx {
        project.getEntry(preview).saveImageData(preview)
        control(plates, '.ci-hcs-thumb', 'Field 1').fire()
        def secondViewer = previewViewer()
        assert secondViewer.imageData.imageType == ImageType.OTHER
        assert project.imageList.size() == 1 && project.getEntry(secondViewer.imageData) == null
        assert control(plates, '.menu-button', 'Import objects').disabled
        assert gui.imageData.is(preview)
        control(plates, '.button', 'Close preview').fire()
        assert previewViewer() == null && gui.imageData.is(preview)
        control(plates, '.ci-hcs-thumb', 'Field 0').fire()
        assert previewViewer() == null
        assert gui.imageData.imageType == ImageType.OTHER
        assert project.getEntry(gui.imageData) != null
        assert gui.imageData.hierarchy.detectionObjects.size() == 552
    }
    onFx {
        def tree = plates.lookup('.tree-view') as TreeView
        def row = tree.root.children.first().children.find { it.value.toString() == 'D' }
        row.expanded = true
        tree.selectionModel.select(row.children.find { it.value.toString() == '07' })
    }
    waitFor('D07 thumbnails') { onFx { control(plates, '.ci-hcs-thumb', 'Field 2') != null } }
    def trialRanges = onFx {
        control(plates, '.ci-hcs-thumb', 'Field 2').fire()
        def viewer = previewViewer()
        assert imageScale(viewer) == [0.345d, 0.345d]
        fullField(viewer)
        def values = ranges(viewer)
        assert values[1][0] > 150 && values[1][1] < 400
        assert values[2][1] < 125
        println 'TRIAL5_D07_2_CONTRAST ' + values
        control(plates, '.button', 'Add to project').fire()
        values
    }
    onFx {
        assert ranges(gui.viewer) == trialRanges
        assert imageScale(gui.viewer) == [0.345d, 0.345d]
        fullField(gui.viewer)
        def entry = project.getEntry(gui.imageData)
        gui.viewer.imageDisplay.setMinMaxDisplay(channel(gui.viewer, 1), 0f, 3294f)
        gui.viewer.imageDisplay.setMinMaxDisplay(channel(gui.viewer, 2), 17f, 113f)
        entry.saveImageData(gui.imageData)
        control(plates, '.button', 'Close plate').fire()
        assert gui.imageData == null && (plates.lookup('.tree-view') as TreeView).root.children.empty
        assert project.imageList.size() == 2
        assert gui.openImageEntry(entry)
    }
    onFx {
        assert ranges(gui.viewer)[1] == trialRanges[1]
        assert ranges(gui.viewer)[2] == [17f, 113f]
        assert (plates.lookup('.tree-view') as TreeView).root.children.empty
        assert imageScale(gui.viewer) == [0.345d, 0.345d]
        gui.imageData.setChanged(false)
        gui.viewer.setImageData(null)
        gui.setProject(null)
        gui.setProject(project)
    }
    onFx {
        assert (plates.lookup('.tree-view') as TreeView).root.children.empty
        addPlate.invoke(plates, readPlate.invoke(null, small), true)
        def tree = plates.lookup('.tree-view') as TreeView
        def row = tree.root.children.first().children.first()
        row.expanded = true
        tree.selectionModel.select(row.children.first())
    }
    waitFor('small plate thumbnails') { onFx { control(plates, '.ci-hcs-thumb', 'Field 0') != null } }
    def smallRanges = onFx {
        control(plates, '.ci-hcs-thumb', 'Field 0').fire()
        def viewer = previewViewer()
        assert imageScale(viewer) == [0.345d, 0.345d]
        fullField(viewer)
        def values = ranges(viewer)
        assert values.size() == 2 && values.every { it[1] > it[0] && it[1] < 2000 }
        println 'CELLS_A01_0_CONTRAST ' + values
        control(plates, '.button', 'Add to project').fire()
        values
    }
    onFx {
        assert ranges(gui.viewer) == smallRanges
        assert imageScale(gui.viewer) == [0.345d, 0.345d]
        fullField(gui.viewer)
        assert project.imageList.size() == 3
        control(plates, '.button', 'Close plate').fire()
        assert gui.imageData == null && (plates.lookup('.tree-view') as TreeView).root.children.empty
    }
    onFx {
        addPlate.invoke(plates, readPlate.invoke(null, fixture), true)
        gui.getMenu('Extensions>CI Workflow', false).items.first().fire()
    }
    def workflow = dialog('CI Workflow')
    Platform.runLater { control(workflow.scene.root, '.button', 'Open…').fire() }
    def open = dialog('Open workflow')
    onFx {
        def pane = open.scene.root
        pane.applyCss()
        pane.lookup('.combo-box').value = 'HCS test.json'
        pane.lookupAll('.button').find { it instanceof Button && it.defaultButton }.fire()
    }
    def graph = onFx { workflow.scene.root.center }
    waitFor('HCS graph and palette') {
        onFx {
            graph.engine.executeScript(
                "document.querySelector('[aria-label=\"Add HCS Plate\"]') !== null && document.querySelector('[data-node=\"plate\"]') !== null")
        }
    }
    def base = URI.create(onFx { graph.engine.location })
    def command = { List args ->
        def request = HttpRequest.newBuilder(base.resolve('command'))
                .header('Origin', base.scheme + '://' + base.authority)
                .header('Content-Type', 'text/plain')
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(args))).build()
        assert HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode() == 200
    }
    command(['configure','plate'])
    def editor = dialog('HCS Plate · Workflow settings')
    onFx {
        def pane = editor.scene.root
        pane.applyCss()
        pane.layout()
        def well = pane.lookupAll('.toggle-button').find { it.accessibleText == 'A01' } as ToggleButton
        def second = pane.lookupAll('.toggle-button').find { it.accessibleText == 'B01' } as ToggleButton
        assert well && second
        assert well.styleClass.contains("ci-hcs-acquired")
        assert second.styleClass.contains("ci-hcs-acquired")
        assert pane.lookup(".tab-pane").tabs.any { it.text == "Plate overview" }
        assert control(pane, ".button", "Select acquired").graphic
        well.fire()
        second.fire()
        assert well.selected && second.selected
        def auto = pane.lookup('#ci-hcs-import-labels')
        assert auto && !auto.selected
        auto.fire()
        control(pane, '.radio-button', 'Assign content').fire()
        control(pane, '.button', 'Apply to selected wells').fire()
        assert well.text == 'CTL'
        assert ['Blank template','Open CSV…','Save matrix CSV…','Save list CSV…'].every { name ->
            def button = control(pane, '.button', name)
            button?.graphic && !button.disabled
        }
        def save = pane.lookupButton(pane.buttonTypes.find { it.text == 'Save Step' })
        assert save?.graphic && !save.disabled
        javax.imageio.ImageIO.write(javafx.embed.swing.SwingFXUtils.fromFXImage(editor.scene.snapshot(null), null),
                'png', root.resolve('plate-editor.png').toFile())
        save.fire()
    }
    waitFor('configured plate step') {
        onFx { graph.engine.executeScript("document.querySelector('[data-node=\"plate\"] .state').textContent.includes('2 wells')") }
    }
    command(['configure','check'])
    def check = dialog('Image Quality Check')
    onFx {
        assert check.scene.root.lookupAll('.check-box').any { it.text.contains('calibration') }
        control(check.scene.root, '.button', 'Cancel').fire()
    }
    onFx {
        def run = workflow.scene.lookup('#workflow-run')
        assert run && !run.disabled
        run.fire()
    }
    waitFor('HCS workflow ran') {
        onFx { workflow.scene.lookup('#workflow-status').text.startsWith('Finished') }
    }
    onFx {
        assert project.imageList.size() == 6
        def fixtureImages = project.imageList.findAll { it.metadata['HCS plate'] == 'Workflow fixture' }
        assert fixtureImages.size() == 3
        assert fixtureImages.every { it.metadata['HCS well content'] == 'CTL' && it.metadata['HCS well'] != 'B02' }
        assert fixtureImages.count { it.readHierarchy().detectionObjects.size() == 8 } == 2
        assert fixtureImages.count { it.readHierarchy().detectionObjects.empty } == 1
    }
    def report = { filename, count ->
        Files.walk(workflows).withCloseable { paths ->
            paths.filter { it.fileName.toString() == filename }.anyMatch {
                gson.fromJson(Files.readString(it), List).size() == count
            }
        }
    }
    assert report('cell-import.json', 3)
    assert report('image-check.json', 3)
    assert report('measurements.json', 2)
    def qcCsv = { step ->
        Files.walk(workflows).withCloseable { paths ->
            def csv = paths.filter { it.fileName.toString() == 'fields.csv' && it.parent.fileName.toString() == step }
                    .findFirst().orElseThrow()
            Files.readAllLines(csv)
        }
    }
    assert !qcCsv('qcraw').first().contains('"Cells"')
    assert qcCsv('qcraw').size() == 4
    def objectRows = qcCsv('qcobjects')
    assert objectRows.first().contains('"Cells"')
    assert objectRows.drop(1).count { it.contains('"true"') } == 2
    assert objectRows.drop(1).count { it.contains('"false"') } == 1
    waitFor('plate quality result button') {
        onFx { graph.engine.executeScript("!document.querySelector('[data-node=qcobjects] .results').disabled") }
    }
    def checkQcReport = {
        def window = dialog('HCS Plate Quality results')
        waitFor('quality report plots and text') {
            onFx {
                def web = window.scene.lookup('.web-view')
                web && web.engine.executeScript(
                        "document.querySelectorAll('#map td').length > 0 && !!document.querySelector('#rows svg') && !!document.querySelector('#columns svg') && (document.getElementById('timeline-panel').hidden || !!document.querySelector('#timeline svg')) && document.getElementById('coverage').textContent.includes('fields')")
            }
        }
        onFx { window.close() }
    }
    command(['results','qcobjects'])
    checkQcReport()
    onFx { gui.getMenu('Extensions>CI HCS', false).items.find { it.text == 'HCS Plate Quality…' }.fire() }
    def qc = dialog('HCS Plate Quality')
    onFx { control(qc.scene.root, '.button', 'Run plate QC').fire() }
    def qcResults = waitFor('standalone quality results button') {
        onFx {
            def button = control(qc.scene.root, '.button', 'Results')
            button != null && !button.disabled ? button : null
        }
    }
    onFx { qcResults.fire() }
    checkQcReport()
    onFx { qc.close() }
    if (System.getenv('CI_HCS_PICO')) {
        def pico = Path.of(System.getenv('CI_HCS_PICO'))
        onFx {
            assert gui.getMenu('Extensions>CI HCS', false).items*.text.contains('Open PICO experiment.db')
            assert gui.getMenu('Extensions>CI HCS OME-Zarr', false) == null
            def openPicoPlate = plates.class.getDeclaredMethod('openPlate', Path)
            openPicoPlate.accessible = true
            openPicoPlate.invoke(plates, pico)
        }
        def picoType = dialog('HCS plate image type')
        onFx {
            picoType.scene.root.applyCss()
            picoType.scene.root.lookupAll('.button').find { it instanceof Button && it.defaultButton }.fire()
        }
        onFx {
            def pref = plates.class.classLoader.loadClass('qupath.ext.cihcs.HcsUi').getDeclaredMethod('initialPlateFolder', Path)
            pref.accessible = true
            assert pref.invoke(null, [null] as Object[]) == pico.toRealPath().parent.parent
            def tree = plates.lookup('.tree-view') as TreeView
            def row = tree.root.children.last().children.first()
            row.expanded = true
            tree.selectionModel.select(row.children.first())
        }
        def picoOverview = openOverview('All fields', 2)
        checkOverviewZoom(picoOverview, true)
        onFx {
            def second = picoOverview.scene.root.lookupAll('.ci-hcs-overview-well').find { it.accessibleText == 'A01' }
            assert second.graphic.children.find { it instanceof ImageView }.image.width > 0
            second.fire()
        }
        waitFor('Pico field thumbnails') {
            onFx { control(plates, '.ci-hcs-thumb', 'Field 0')?.graphic?.image != null }
        }
        onFx {
            control(plates, '.ci-hcs-thumb', 'Field 0').fire()
            def viewer = previewViewer()
            assert imageScale(viewer) == [0.345d, 0.345d] && viewer.imageData.server.nResolutions() == 11
            assert viewer.imageData.server.getChannel(0).name == 'dapi'
            assert project.imageList.size() == 6
            control(plates, '.button', 'Add to project').fire()
            assert project.imageList.size() == 7 && previewViewer() == null
            assert control(plates, '.menu-button', 'Import objects').disabled
        }
        println 'HCS_PICO_PREVIEW_OK'
    }
    println 'HCS_DESKTOP_WORKFLOW_OK'
} finally {
    Platform.exit()
}
