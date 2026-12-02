import { createHash } from 'node:crypto';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

const [source, destination] = process.argv.slice(2);
if (!source || !destination) {
    throw new Error('Usage: node tools/convert-live-action-sr.mjs <model directory> <output directory>');
}

const profiles = [
    { name: 'balanced', channels: 16, sha256: '0fe460d240295ff3bf8471b9901a4e12fd6e88348d6f6fe6af8578d0c8e7b17b' },
    { name: 'quality', channels: 32, sha256: '33f754ab4bf0158a313e095179dfb0eb3b05ac98ffc339776a802b9496e151ee' },
];

mkdirSync(destination, { recursive: true });
for (const { name, channels, sha256 } of profiles) {
    const json = readFileSync(join(source, `${name}.json`));
    const hash = createHash('sha256').update(json).digest('hex');
    if (hash !== sha256) throw new Error(`Unexpected upstream ${name}.json SHA-256: ${hash}`);
    const model = JSON.parse(json);
    if (model.arch !== 'artcnn-like' || model.channels !== channels || model.scale !== 2
            || model.residual !== 'bilinear' || (model.luma ?? 'bt709') !== 'bt709'
            || model.layers.length !== 8 || model.layers[7].type !== 'depth_to_space'
            || model.layers[7].scale !== 2) {
        throw new Error(`Invalid ${name} model`);
    }

    const packed = [];
    for (const [index, layer] of model.layers.slice(0, 7).entries()) {
        const inputs = index === 0 ? 1 : channels;
        const outputs = index === 6 ? 4 : channels;
        if (layer.type !== 'conv3x3' || layer.in !== inputs || layer.out !== outputs
                || layer.relu !== (index !== 6) || layer.weights.length !== inputs * outputs * 9
                || layer.bias.length !== outputs) {
            throw new Error(`Invalid ${name} convolution ${index + 1}`);
        }
        // Store each group as its bias vec4, then a vec4 of output weights per tap and input.
        for (let group = 0; group < outputs; group += 4) {
            packed.push(...layer.bias.slice(group, group + 4));
            for (let tap = 0; tap < 9; tap++) {
                for (let input = 0; input < inputs; input++) {
                    for (let output = group; output < group + 4; output++) {
                        packed.push(layer.weights[(output * inputs + input) * 9 + tap]);
                    }
                }
            }
        }
    }
    if (!packed.every(Number.isFinite)) throw new Error(`Non-finite ${name} weight`);
    const binary = Buffer.alloc(packed.length * 4);
    for (const [index, weight] of packed.entries()) binary.writeFloatLE(weight, index * 4);
    writeFileSync(join(destination, `live-action-sr-${name}.bin`), binary);
}
