package dev.hongguo.enhancer;

import java.util.List;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static dev.hongguo.enhancer.Resolution.plan;

public final class ResolutionTest {
    private static final Resolution.Size PORTRAIT = size(2064, 3096);
    private static final Resolution.Size LANDSCAPE = PORTRAIT.rotated();

    @Test public void onlyDecodedDimensionsNeedTheTextureRotation() {
        Resolution.Size view = size(540, 960);
        assertEquals(view, Resolution.frameSize(null, view, PORTRAIT, true));
        assertEquals(PORTRAIT, Resolution.frameSize(null, null, PORTRAIT, false));
        assertEquals(view.rotated(), Resolution.frameSize(view, null, PORTRAIT, true));
        org.junit.Assert.assertNull(Resolution.frameSize(null, null, null, false));
    }

    @Test public void defaultInputResizesOnlySourcesAboveTolerance() {
        assertEquals(size(720, 1280), plan(size(1080, 1920), 720, 1080, PORTRAIT).input());
        assertEquals(size(720, 1280), plan(size(720, 1280), 720, 1080, PORTRAIT).input());
        assertEquals(size(480, 853), plan(size(480, 853), 720, 1080, PORTRAIT).input());
        assertEquals(size(756, 1344), plan(size(756, 1344), 720, 1080, PORTRAIT).input());
        assertEquals(size(720, 1280), plan(size(757, 1346), 720, 1080, PORTRAIT).input());
    }

    @Test public void minimumSelectableInputStillPreservesSmallerSources() {
        assertEquals(size(540, 960), plan(size(1080, 1920), 540, 1080, PORTRAIT).input());
        assertEquals(size(360, 640), plan(size(360, 640), 540, 1080, PORTRAIT).input());
    }

    @Test public void outputPresetsAreClampedInBothAxes() {
        Resolution.Size source = size(720, 1280);
        assertEquals(size(1080, 1920), plan(source, 720, 1080, PORTRAIT).output());
        assertEquals(size(1440, 2560), plan(source, 720, 1440, PORTRAIT).output());
        assertEquals(size(1741, 3096), plan(source, 720, 2160, PORTRAIT).output());
        assertEquals(size(1741, 3096), plan(source, 720, 0, PORTRAIT).output());
        assertEquals(size(1280, 720), plan(source.rotated(), 720, 1080, size(1280, 720)).output());
    }

    @Test public void outputHeightUsesLandscapeScreenWidthInEitherOrientation() {
        Resolution.Size source = size(720, 1280);
        assertEquals(size(1741, 3096), plan(source, 720, 0, PORTRAIT).output());
        assertEquals(size(1741, 3096), plan(source, 720, 0, LANDSCAPE).output());
        assertEquals(size(1440, 2560), plan(source, 720, 1440, LANDSCAPE).output());
        assertEquals(size(1741, 3096), plan(source, 720, 2160, LANDSCAPE).output());
        assertEquals(size(3096, 1741), plan(source.rotated(), 720, 0, LANDSCAPE).output());
    }

    @Test public void selectedOutputCanBeBelowProcessingInput() {
        var sizing = plan(size(1440, 2560), 1440, 1080, PORTRAIT);
        assertEquals(size(1440, 2560), sizing.input());
        assertEquals(size(1080, 1920), sizing.output());
    }

    @Test public void sourceAlreadyCoversWindowEvenWhenProcessingInputIsCapped() {
        var sizing = plan(size(1080, 1920), 720, 1080, PORTRAIT);
        assertTrue(Resolution.needsUpscale(sizing.input(), sizing.output()));
        assertFalse(Resolution.needsUpscale(sizing.source(), sizing.output()));
        assertTrue(Resolution.needsUpscale(sizing.source(), size(1081, 1920)));
    }

    @Test public void modelScaleIsTheSmallestFactorCoveringBothWindowAxes() {
        assertEquals(1, Resolution.modelScale(size(720, 1280), size(720, 1280)));
        assertEquals(1, Resolution.modelScale(size(720, 1280), size(540, 960)));
        assertEquals(2, Resolution.modelScale(size(720, 1280), size(1080, 1920)));
        assertEquals(2, Resolution.modelScale(size(720, 1280), size(720, 1281)));
        assertEquals(3, Resolution.modelScale(size(720, 1280), size(2160, 3840)));
        assertEquals(3, Resolution.modelScale(size(720, 1280), size(1440, 2561)));
        assertEquals(4, Resolution.modelScale(size(540, 960), size(2160, 3840)));
        assertEquals(4, Resolution.modelScale(size(576, 1024), size(2160, 3840)));
        assertEquals(5, Resolution.modelScale(size(480, 852), size(2160, 3840)));
    }

    @Test public void keepModelCapsTheWindowAtNativeFourTimes() {
        assertEquals(size(1920, 3408), Resolution.limitToModel(size(480, 852), size(2160, 3834)));
        assertEquals(size(2160, 3840), Resolution.limitToModel(size(540, 960), size(2160, 3840)));
    }

    @Test public void statusChainRetainsIntermediateAndNonAdjacentRepeatedSizes() {
        var source = size(1080, 1920);
        var input = size(720, 1280);
        var output = size(1440, 2560);
        assertEquals(List.of(source, input, output, source),
                Resolution.chain(source, List.of(source, input, input, output), source));
        assertEquals(List.of(input, output), Resolution.chain(input, List.of(input, output), output));
        assertEquals(List.of(source), Resolution.chain(source, List.of(), null));
    }

    private static Resolution.Size size(int width, int height) { return new Resolution.Size(width, height); }
}
