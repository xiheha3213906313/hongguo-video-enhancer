import { createHash } from 'node:crypto';
import { readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

// Read the constants from the pinned TensorFlow GraphDefs without a TensorFlow runtime.
function fields(bytes) {
    let offset = 0;
    function varint() {
        let result = 0;
        for (let shift = 0; shift <= 49; shift += 7) {
            if (offset >= bytes.length) throw new Error('Truncated protobuf');
            const byte = bytes[offset++];
            result += (byte & 127) * 2 ** shift;
            if (byte < 128) return result;
        }
        throw new Error('Oversized protobuf varint');
    }
    const result = [];
    while (offset < bytes.length) {
        const key = varint();
        const wireType = key % 8;
        const number = Math.floor(key / 8);
        if (wireType === 0) {
            result.push([number, varint()]);
            continue;
        }
        const length = wireType === 2 ? varint() : wireType === 5 ? 4 : wireType === 1 ? 8 : -1;
        if (length < 0 || offset + length > bytes.length) throw new Error('Invalid protobuf field');
        result.push([number, bytes.subarray(offset, offset + length)]);
        offset += length;
    }
    return result;
}

const get = (message, id) => message.find(([field]) => field === id)?.[1];
const repeated = (message, id) => message.filter(([field]) => field === id).map(([, value]) => value);

export function modelConstants(graph) {
    const tensors = new Map();
    for (const entry of repeated(fields(graph), 1)) {
        const node = fields(entry);
        if (get(node, 2).toString() !== 'Const') continue;
        const value = repeated(node, 5).map(fields).find(attr => get(attr, 1).toString() === 'value');
        const tensor = fields(get(fields(get(value, 2)), 8));
        if (get(tensor, 1) !== 1) continue;
        const shape = repeated(fields(get(tensor, 2)), 2).map(dim => get(fields(dim), 1));
        const data = get(tensor, 4) ?? Buffer.concat(repeated(tensor, 5));
        if (!data.length || data.length !== 4 * shape.reduce((total, dim) => total * dim, 1)) {
            throw new Error('Invalid tensor: ' + get(node, 1));
        }
        tensors.set(get(node, 1).toString(), {
            shape,
            values: Array.from({ length: data.length / 4 }, (_, index) => data.readFloatLE(index * 4)),
        });
    }
    return tensors;
}

const checksums = {
    3: '58e72d0c4231b8e754180e787d7348f45ae6230ee3c5af7dc12b558467f593f7',
    4: '92a9f57c28494813b4dc073b51a300cb909401454d77541bcdc96b4d55901d02',
};

function packModel(tensors, scale) {
    const layers = [[5, 1, 32], [1, 32, 5], [3, 5, 5], [1, 5, 32], [1, 32, scale * scale]];
    const packed = [];
    for (const [index, [kernel, channels, outputs]] of layers.entries()) {
        const layer = index + 1;
        const final = layer === layers.length;
        const { shape, values } = tensors.get('f' + layer);
        const { values: bias } = tensors.get('b' + layer);
        const slope = final ? [] : tensors.get('alpha' + layer).values;
        if (shape.join() !== [kernel, kernel, channels, outputs].join()
                || bias.length !== (final ? 1 : outputs) || (!final && slope.length !== outputs)) {
            throw new Error('Unexpected FSRCNN layer ' + layer);
        }
        const taps = kernel * kernel * channels;
        const groups = Math.ceil(outputs / 4);
        const texture = Buffer.alloc((taps + 2) * groups * 16);
        for (let group = 0; group < groups; group++) {
            for (let channel = 0; channel < 4 && group * 4 + channel < outputs; channel++) {
                const output = group * 4 + channel;
                for (let coefficient = 0; coefficient < taps + 2; coefficient++) {
                    const value = coefficient < taps ? values[coefficient * outputs + output]
                        : coefficient === taps ? bias[final ? 0 : output] : final ? 1 : slope[output];
                    texture.writeFloatLE(value, ((group * (taps + 2) + coefficient) * 4 + channel) * 4);
                }
            }
        }
        packed.push(texture);
    }
    return Buffer.concat(packed);
}

if (process.argv[2]) {
    const [inputDirectory, outputDirectory] = process.argv.slice(2);
    for (const scale of [3, 4]) {
        const model = readFileSync(join(inputDirectory, 'FSRCNN-small_x' + scale + '.pb'));
        if (createHash('sha256').update(model).digest('hex') !== checksums[scale]) {
            throw new Error('Unexpected upstream FSRCNN-small weight checksum for ' + scale + '×');
        }
        writeFileSync(join(outputDirectory, 'fsrcnn-small-x' + scale + '.bin'), packModel(modelConstants(model), scale));
    }
}
