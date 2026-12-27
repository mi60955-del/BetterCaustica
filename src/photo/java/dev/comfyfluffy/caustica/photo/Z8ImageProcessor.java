package dev.comfyfluffy.caustica.photo;

import java.awt.image.BufferedImage;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

/** Integrates charge and stores the sensor mosaic before demosaicing. */
record Z8ImageProcessor(Z8PhotoSize size, short[] mosaic, int white) {
    static Z8ImageProcessor expose(Z8Frame frame, Z24120Optics.Exposure optics, Z8PhotoSize size,
                                   SensorFormat sensor, double seconds, int iso, long seed, AtomicInteger rowsDone,
                                   int samples, boolean openMount) {
        int width = size.width, height = size.height;
        short[] mosaic = new short[width*height];
        var opticsSampler = openMount ? frame.openMountSampler(size) : frame.sampler(optics,size,sensor,samples);
        var response = sensor.response(size);
        var readout = RecordingMedia.Readout.forIso(iso,optics != null || openMount);
        IntStream.range(0,height).parallel().forEach(y -> {
            var cmosNoise = new Random(seed+0x9e3779b97f4a7c15L*y);
            for (int x = 0; x < width; x++) {
                int index = y*width+x;
                int band = RecordingMedia.filter(x,y);
                mosaic[index] = (short)response.code(opticsSampler.sample(x,y,band),band,seconds,readout,cmosNoise);
            }
            rowsDone.incrementAndGet();
        });
        return new Z8ImageProcessor(size,mosaic,response.white());
    }

    /**
     * Charges the sensor from a frame whose light already carries the lens: the trace formed the image, so
     * this only reads it at the sensor's grid and lets {@link RecordingMedia} turn flux into electrons.
     *
     * <p>The frame's values are scene luminance relative to the sensor model's correctly exposed white, not
     * photon flux: {@code fluxPerRadiance} is the lens's throughput times the flux that white represents,
     * the same conversion the gathered sampler applies. Without it a trace delivers a millionth of the
     * light a photosite needs to charge and the photograph develops black.
     *
     * <p>The exposure is the shutter and ISO the photographer dialled, exactly as in the gathered path —
     * what changes is where the light came from, not what the sensor does with it.
     */
    static Z8ImageProcessor exposeLinear(Z8Frame frame, Z8PhotoSize size, SensorFormat sensor, double seconds,
                                         int iso, long seed, AtomicInteger rowsDone, double fluxPerRadiance,
                                         Z24120Field field) {
        int width = size.width, height = size.height;
        short[] mosaic = new short[width*height];
        var sampler = frame.linearSampler(size);
        var response = sensor.response(size);
        var readout = RecordingMedia.Readout.forIso(iso,true);
        IntStream.range(0,height).parallel().forEach(y -> {
            var cmosNoise = new Random(seed+0x9e3779b97f4a7c15L*y);
            for (int x = 0; x < width; x++) {
                int index = y*width+x;
                int band = RecordingMedia.filter(x,y);
                double illumination = field == null ? 1 : field.transmission(Z24120Field.radiusSquared(
                        2*(x+.5)/width-1,2*(y+.5)/height-1,size.aspect()));
                mosaic[index] = (short)response.code(fluxPerRadiance*illumination*sampler.sample(x,y,band),
                        band,seconds,readout,cmosNoise);
            }
            rowsDone.incrementAndGet();
        });
        return new Z8ImageProcessor(size,mosaic,response.white());
    }

    BufferedImage cmos() {
        return RecordingMedia.demosaic(mosaic,size.width,size.height,true,white);
    }
}
