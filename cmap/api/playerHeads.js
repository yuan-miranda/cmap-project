export default async function handler(req, res) {
    const { tag } = req.query;
    if (!tag) return res.status(400).json({ error: 'Missing tag parameter' });

    try {
        const jsonRes = await fetch(`https://bedrockviewer.com/profile/${encodeURIComponent(tag)}/json`);
        if (!jsonRes.ok) return res.status(404).json({ error: 'Profile not found' });

        const playerData = await jsonRes.json();
        const avatarUrl = playerData.avatar_url;
        const thumbnailUrl = playerData.thumbnail_url
            ? new URL(playerData.thumbnail_url, 'https://bedrockviewer.com').toString()
            : null;

        const imageCandidates = [avatarUrl, thumbnailUrl].filter(Boolean);
        if (!imageCandidates.length) {
            return res.status(404).json({ error: 'No avatar image URL found in player data' });
        }

        let imageRes = null;
        let imageUrl = null;
        for (const candidate of imageCandidates) {
            const response = await fetch(candidate);
            if (response.ok) {
                imageRes = response;
                imageUrl = candidate;
                break;
            }
        }

        if (!imageRes) {
            return res.status(502).json({
                error: 'Failed to fetch avatar image from upstream sources',
                attempted: imageCandidates,
            });
        }

        const arrayBuffer = await imageRes.arrayBuffer();
        const buffer = Buffer.from(arrayBuffer);
        const mimeType = imageRes.headers.get('content-type') || 'image/png';
        const base64Data = `data:${mimeType};base64,${buffer.toString('base64')}`;

        return res.status(200).json({ base64: base64Data, source: imageUrl });
    } catch (error) {
        return res.status(500).json({ error: 'Server error fetching data' });
    }
}