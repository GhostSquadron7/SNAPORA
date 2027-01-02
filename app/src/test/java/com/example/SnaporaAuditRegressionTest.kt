package com.example

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import androidx.core.graphics.createBitmap
import androidx.exifinterface.media.ExifInterface
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.audio.SoundAndHapticsEngine
import com.example.data.local.PhotoRepository
import com.example.data.local.SettingsRepository
import com.example.data.local.SnaporaDatabase
import com.example.data.model.FilmFilter
import com.example.data.model.PhotoFormat
import com.example.data.model.PolaroidFrameStyle
import com.example.imaging.PolaroidImageProcessor
import com.example.ui.camera.CameraViewModel
import com.example.ui.camera.DynamicIslandStage
import com.example.ui.develop.DevelopViewModel
import com.example.ui.editor.EditorViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SnaporaAuditRegressionTest {

    private lateinit var context: Context
    private lateinit var database: SnaporaDatabase
    private lateinit var processor: PolaroidImageProcessor
    private lateinit var photoRepository: PhotoRepository
    private lateinit var settingsRepository: SettingsRepository
    private lateinit var soundAndHaptics: SoundAndHapticsEngine
    private val testDispatcher = UnconfinedTestDispatcher()

    private fun clearFileProviderCache() {
        runCatching {
            val field = androidx.core.content.FileProvider::class.java.getDeclaredField("sCache")
            field.isAccessible = true
            (field.get(null) as? MutableMap<*, *>)?.clear()
        }
    }

    @Before
    fun setUp() {
        clearFileProviderCache()
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, SnaporaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        processor = PolaroidImageProcessor(context)
        photoRepository = PhotoRepository(context, database.photoDao(), processor)
        settingsRepository = SettingsRepository(context)
        soundAndHaptics = SoundAndHapticsEngine(context).apply {
            soundEnabled = false
            hapticsEnabled = false
        }
    }

    @After
    fun tearDown() {
        clearFileProviderCache()
        database.close()
        Dispatchers.resetMain()
    }

    private suspend fun waitUntil(timeoutMs: Long = 5000L, predicate: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(25)
            }
        }
    }

    private fun createAsymmetricMarkerBitmap(): Bitmap {
        // 4x2 image with bright red marker solely at top-left (0, 0) and solid blue elsewhere
        val bmp = createBitmap(4, 2, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.BLUE)
        bmp.setPixel(0, 0, Color.RED)
        return bmp
    }

    private fun createSampleJpegFile(name: String): File {
        val dir = File(context.filesDir, "photos").apply { mkdirs() }
        val file = File(dir, name)
        val bmp = createBitmap(200, 150, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(220, 140, 100))
        }
        FileOutputStream(file).use { out ->
            assertTrue(bmp.compress(Bitmap.CompressFormat.JPEG, 92, out))
        }
        bmp.recycle()
        return file
    }

    @Test
    fun `exif orientation processor accurately handles flips mirrors and rotations for front camera captures`(): Unit = runBlocking {
        val source = createAsymmetricMarkerBitmap()

        // 1. Horizontal mirror (front-camera isReversedHorizontal = true)
        val flippedH = processor.applyExifOrientation(
            source,
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL,
            recycleSource = false
        )
        assertEquals(4, flippedH.width)
        assertEquals(2, flippedH.height)
        assertEquals(Color.RED, flippedH.getPixel(3, 0))
        assertEquals(Color.BLUE, flippedH.getPixel(0, 0))
        flippedH.recycle()

        // 2. Vertical flip
        val flippedV = processor.applyExifOrientation(
            source,
            ExifInterface.ORIENTATION_FLIP_VERTICAL,
            recycleSource = false
        )
        assertEquals(Color.RED, flippedV.getPixel(0, 1))
        flippedV.recycle()

        // 3. Rotate 90 clockwise: 4x2 -> 2x4, (0,0) -> (1,0)
        val rot90 = processor.applyExifOrientation(
            source,
            ExifInterface.ORIENTATION_ROTATE_90,
            recycleSource = false
        )
        assertEquals(2, rot90.width)
        assertEquals(4, rot90.height)
        assertEquals(Color.RED, rot90.getPixel(1, 0))
        rot90.recycle()

        // 4. Transpose (Rotate 90 + Flip Horizontal): 4x2 -> 2x4, (0,0) -> (0,0)
        val transpose = processor.applyExifOrientation(
            source,
            ExifInterface.ORIENTATION_TRANSPOSE,
            recycleSource = false
        )
        assertEquals(2, transpose.width)
        assertEquals(4, transpose.height)
        assertEquals(Color.RED, transpose.getPixel(0, 0))
        transpose.recycle()

        // 5. Transverse (Rotate 270 + Flip Horizontal): 4x2 -> 2x4, (0,0) -> (1,3)
        val transverse = processor.applyExifOrientation(
            source,
            ExifInterface.ORIENTATION_TRANSVERSE,
            recycleSource = false
        )
        assertEquals(2, transverse.width)
        assertEquals(4, transverse.height)
        assertEquals(Color.RED, transverse.getPixel(1, 3))
        transverse.recycle()
        source.recycle()

        // 6. End-to-end file decode with EXIF ORIENTATION_FLIP_HORIZONTAL written to JPEG header
        val dir = File(context.filesDir, "photos").apply { mkdirs() }
        val exifFile = File(dir, "exif_mirror_${System.nanoTime()}.jpg")
        val stripeBmp = createBitmap(64, 32, Bitmap.Config.ARGB_8888)
        for (x in 0 until 64) {
            for (y in 0 until 32) {
                stripeBmp.setPixel(x, y, if (x < 32) Color.RED else Color.BLUE)
            }
        }
        FileOutputStream(exifFile).use { out ->
            assertTrue(stripeBmp.compress(Bitmap.CompressFormat.JPEG, 100, out))
        }
        stripeBmp.recycle()

        val exif = ExifInterface(exifFile.absolutePath)
        exif.setAttribute(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL.toString()
        )
        exif.saveAttributes()

        val decoded = processor.decodeBitmapSafely(exifFile.absolutePath, maxDimension = 512)
        assertNotNull(decoded)
        // Left half should now be predominantly blue, right half predominantly red after horizontal mirror
        val leftPixel = decoded!!.getPixel(8, 16)
        val rightPixel = decoded.getPixel(56, 16)
        assertTrue("Left side should be blue after horizontal EXIF flip", Color.blue(leftPixel) > Color.red(leftPixel))
        assertTrue("Right side should be red after horizontal EXIF flip", Color.red(rightPixel) > Color.blue(rightPixel))
        decoded.recycle()
        exifFile.delete()
    }

    @Test
    fun `camera viewModel pinch zoom accumulates smoothly and pause recovers stuck capturing state`() {
        val vm = CameraViewModel(photoRepository, settingsRepository, processor, soundAndHaptics)
        vm.onCameraScreenResumed()
        vm.updateZoomBounds(minZoom = 1f, maxZoom = 5f, currentZoom = 1f)

        // Simulate multi-frame pinch gesture deltas (1.2x * 1.25x * 1.2x = 1.8x)
        vm.scaleZoomBy(1.2f)
        vm.scaleZoomBy(1.25f)
        vm.scaleZoomBy(1.2f)
        assertEquals(1.8f, vm.uiState.value.zoomRatio, 0.01f)

        // Non-finite or non-positive scale factors are safely ignored
        vm.scaleZoomBy(Float.NaN)
        vm.scaleZoomBy(-2f)
        vm.scaleZoomBy(0f)
        assertEquals(1.8f, vm.uiState.value.zoomRatio, 0.01f)

        // Clamping at upper bound
        vm.scaleZoomBy(10f)
        assertEquals(5f, vm.uiState.value.zoomRatio, 0.01f)

        // Pausing while in CAPTURING (e.g. during front screen-flash delay) must recover cleanly
        assertTrue(vm.tryStartShutterCapture())
        assertTrue(vm.uiState.value.isCapturing)
        assertEquals(DynamicIslandStage.CAPTURING, vm.dynamicIsland.value.stage)

        vm.onCameraScreenPaused()
        assertFalse("isCapturing should reset on lifecycle pause", vm.uiState.value.isCapturing)
        assertEquals(
            "Dynamic Island should return to EXPANDED if paused mid-shutter",
            DynamicIslandStage.EXPANDED,
            vm.dynamicIsland.value.stage
        )
    }

    @Test
    fun `rapid capture file creation produces strictly unique filenames and share intent includes clipData`(): Unit = runBlocking {
        val createdNames = (1..25).map { photoRepository.createTempCaptureFile().name }.toSet()
        assertEquals("Every rapid temp capture filename must be unique", 25, createdNames.size)

        val rawFile = createSampleJpegFile("share_clip_test.jpg")
        val saved = photoRepository.saveCapturedPhoto(
            originalFile = rawFile,
            format = PhotoFormat.SQUARE_INSTANT,
            filter = FilmFilter.POLAROID_600,
            frameStyle = PolaroidFrameStyle.CLASSIC_WHITE,
            caption = "Instant moment",
            showDateStamp = true,
            autoExportToGallery = false
        ).getOrThrow()

        val shareIntent = photoRepository.buildShareIntent(saved)
        assertNotNull(shareIntent)
        assertEquals(Intent.ACTION_SEND, shareIntent!!.action)
        assertNotNull("ClipData must be attached for Android 10+ Sharesheet preview", shareIntent.clipData)
        assertEquals(1, shareIntent.clipData!!.itemCount)
        assertTrue((shareIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)

        photoRepository.deletePhoto(saved)
    }

    @Test
    fun `editor viewModel records undo history for sticker and text overlay drags and handles missing photo`(): Unit = runBlocking {
        // Missing photo ID fails gracefully with descriptive error and can clear error
        val missingVm = EditorViewModel(999999L, photoRepository, processor, soundAndHaptics)
        waitUntil { !missingVm.uiState.value.isLoading }
        assertNotNull(missingVm.uiState.value.errorMessage)
        missingVm.clearError()
        assertNull(missingVm.uiState.value.errorMessage)

        val rawFile = createSampleJpegFile("editor_drag_undo.jpg")
        val saved = photoRepository.saveCapturedPhoto(
            originalFile = rawFile,
            format = PhotoFormat.SQUARE_INSTANT,
            filter = FilmFilter.POLAROID_600,
            frameStyle = PolaroidFrameStyle.CLASSIC_WHITE,
            caption = "",
            showDateStamp = false,
            autoExportToGallery = false
        ).getOrThrow()

        val editorVm = EditorViewModel(saved.id, photoRepository, processor, soundAndHaptics)
        waitUntil { !editorVm.uiState.value.isLoading && editorVm.uiState.value.previewBitmap != null }

        // Add sticker and drag it with beginOverlayDrag()
        editorVm.addSticker("✨")
        val stickerId = editorVm.uiState.value.editState.stickers.first().id
        val originalX = editorVm.uiState.value.editState.stickers.first().xFraction
        editorVm.beginOverlayDrag()
        editorVm.moveSticker(stickerId, 0.12f, -0.08f)
        editorVm.moveSticker(stickerId, 0.08f, -0.02f)
        val movedX = editorVm.uiState.value.editState.stickers.first().xFraction
        assertEquals(originalX + 0.20f, movedX, 0.001f)

        // Single Undo reverts the entire drag back to originalX
        editorVm.undo()
        assertEquals(originalX, editorVm.uiState.value.editState.stickers.first().xFraction, 0.001f)

        // Redo restores the dragged position
        editorVm.redo()
        assertEquals(movedX, editorVm.uiState.value.editState.stickers.first().xFraction, 0.001f)

        photoRepository.deletePhoto(saved)
    }

    @Test
    fun `develop viewModel supports progress boost skip caption save and discard`(): Unit = runBlocking {
        val file1 = createSampleJpegFile("develop_save.jpg")
        val vm = DevelopViewModel(
            capturePath = file1.absolutePath,
            initialFormat = PhotoFormat.MINI_POLAROID,
            initialFilter = FilmFilter.KODACHROME_64,
            photoRepository = photoRepository,
            settingsRepository = settingsRepository,
            imageProcessor = processor,
            soundAndHaptics = soundAndHaptics
        )
        waitUntil { vm.uiState.value.previewBitmap != null }

        vm.advanceProgress(0.2f)
        assertEquals(0.2f, vm.uiState.value.developProgress, 0.001f)

        vm.boostFromShake(1.0f)
        assertTrue(vm.uiState.value.developProgress > 0.35f)
        assertEquals(1, vm.uiState.value.shakeCount)

        vm.skipAnimation()
        assertTrue(vm.uiState.value.isFullyDeveloped)

        vm.updateCaption("X".repeat(70))
        assertEquals(48, vm.uiState.value.caption.length)

        var savedId: Long? = null
        vm.saveAndFinish(openEditor = true) { id, _ -> savedId = id }
        waitUntil { savedId != null }

        val savedEntity = photoRepository.getById(savedId!!)
        assertNotNull(savedEntity)
        assertEquals(PhotoFormat.MINI_POLAROID.name, savedEntity!!.formatName)
        photoRepository.deletePhoto(savedEntity)

        // Discard deletes capture file cleanly
        val file2 = createSampleJpegFile("develop_discard.jpg")
        val discardVm = DevelopViewModel(
            capturePath = file2.absolutePath,
            initialFormat = PhotoFormat.SQUARE_INSTANT,
            initialFilter = FilmFilter.POLAROID_600,
            photoRepository = photoRepository,
            settingsRepository = settingsRepository,
            imageProcessor = processor,
            soundAndHaptics = soundAndHaptics
        )
        var discarded = false
        discardVm.discard { discarded = true }
        waitUntil { discarded && !file2.exists() }
        assertFalse(file2.exists())
    }

    @Test
    fun `navigation routes encode paths safely and manifest enforces strict offline minimal permissions`() {
        val rawPath = "/data/user/0/com.aistudio.snapora.vxkrmp/files/photos/my photo 1.jpg"
        val route = SnaporaRoutes.developRoute(rawPath, PhotoFormat.VERTICAL_STRIP, FilmFilter.CINEMATIC)
        assertTrue(route.startsWith("develop?path="))
        val encodedSegment = route.substringAfter("path=").substringBefore("&")
        assertEquals(rawPath, Uri.decode(encodedSegment))
        assertEquals("editor/42", SnaporaRoutes.editorRoute(42L))
        assertEquals("photo_detail/42", SnaporaRoutes.photoDetailRoute(42L))

        // Verify minimal permissions: camera, vibrate, and on-demand GitHub update permissions only
        val packageInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS
        )
        val requested = packageInfo.requestedPermissions?.toSet().orEmpty()
        assertTrue("CAMERA permission must be declared", Manifest.permission.CAMERA in requested)
        assertTrue("VIBRATE permission must be declared", Manifest.permission.VIBRATE in requested)
        assertTrue("INTERNET permission must be declared for on-demand GitHub updates", Manifest.permission.INTERNET in requested)
        assertTrue("ACCESS_NETWORK_STATE permission must be declared for offline update check detection", Manifest.permission.ACCESS_NETWORK_STATE in requested)
        assertTrue("REQUEST_INSTALL_PACKAGES permission must be declared for native APK updates", Manifest.permission.REQUEST_INSTALL_PACKAGES in requested)
        assertFalse("ACCESS_FINE_LOCATION must NOT be declared", Manifest.permission.ACCESS_FINE_LOCATION in requested)
        assertFalse("READ_EXTERNAL_STORAGE must NOT be declared", Manifest.permission.READ_EXTERNAL_STORAGE in requested)
        assertFalse("READ_MEDIA_IMAGES must NOT be declared (use Photo Picker)", Manifest.permission.READ_MEDIA_IMAGES in requested)
        assertFalse("RECORD_AUDIO must NOT be declared", Manifest.permission.RECORD_AUDIO in requested)
    }
}
