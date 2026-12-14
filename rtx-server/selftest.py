"""Offline checks using the same packet, inference and return path as playback."""

from fractions import Fraction

from pipeline import VideoPipeline
from wire import Codec, FRAME, Frame, Model, ProtocolError, parameter_sets


LEVELS = (40, 90, 140, 190)


def samples(codec, width, height, fps):
    """Make a short sequence with a distinct luma level for every input frame."""
    import av

    encoder = av.CodecContext.create("libx264" if codec == Codec.AVC else "libx265", "w")
    encoder.width, encoder.height = width, height
    encoder.pix_fmt = "yuv420p"
    encoder.framerate, encoder.time_base = Fraction(fps), Fraction(1, fps)
    encoder.max_b_frames = 0
    options = {"preset": "ultrafast", "tune": "zerolatency"}
    if codec == Codec.HEVC:
        options["x265-params"] = "pools=none:frame-threads=1:log-level=error"
    encoder.options = options
    encoder.open()
    for index, level in enumerate(LEVELS):
        image = av.VideoFrame(width, height, "yuv420p")
        for plane, value in zip(image.planes, (level, 128, 128)):
            plane.update(bytes([value]) * plane.buffer_size)
        image.pts = index
        packet, = encoder.encode(image)
        yield Frame(index + 1, index * 1_000_000 // fps, 1_000_000_000 + index * 1_000_000_000 // fps,
                    packet.is_keyframe, 0, bytes(packet))


def check_stream(spec, device):
    """Exercise both codecs and verify the returned pictures without opening a listener."""
    import av

    decoder = av.CodecContext.create(spec.codec.ffmpeg, "r")
    decoder.thread_count = 1
    pipeline = VideoPipeline(spec, device)
    inputs = []
    means = []
    try:
        for frame in samples(spec.codec, spec.input_width, spec.input_height, spec.fps):
            if not inputs:
                pipeline.configure(parameter_sets(frame.video, spec.codec))
            inputs.append(frame)
            for config, payload in pipeline.process(frame):
                if not means:
                    if not config or parameter_sets(config, spec.codec) != config:
                        raise ProtocolError("Invalid first return configuration")
                elif config is not None:
                    raise ProtocolError("Unexpected return configuration change")
                seq, pts, capture, key, model = FRAME.unpack_from(payload)
                expected = inputs[len(means)]
                if ((seq, pts, capture, model) != (expected.sequence, expected.pts, expected.capture_ns, spec.model)
                        or (not means and not key)):
                    raise ProtocolError("Invalid video or timing metadata in the return stream")
                # The receiver gets its configuration separately, just as MediaCodec does.
                picture, = decoder.decode(av.Packet((config or b"") + payload[FRAME.size:]))
                if (picture.width, picture.height) != (spec.output_width, spec.output_height):
                    raise ProtocolError("Unexpected return dimensions")
                means.append(float(picture.to_ndarray(format="yuv420p")[:picture.height].mean()))
    finally:
        pipeline.close()
    if len(means) != len(LEVELS) or any(right <= left + 10 for left, right in zip(means, means[1:])):
        raise ProtocolError(f"Missing, frozen or reordered return frames: {means}")
    if spec.model == Model.PASSTHROUGH and any(abs(x - y) > 4 for x, y in zip(means, LEVELS)):
        raise ProtocolError(f"Diagnostic luma changed unexpectedly: {means}")
    return means
