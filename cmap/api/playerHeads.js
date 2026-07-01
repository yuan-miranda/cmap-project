export default async function handler(req, res) {
    const { tag } = req.query;
    if (!tag) return res.status(400).json({ error: 'Missing tag parameter' });

    try {
        const jsonRes = await fetch(`https://bedrockviewer.com/profile/${encodeURIComponent(tag)}/json`);
        if (!jsonRes.ok) return res.status(404).json({ error: 'Profile not found' });

        const playerData = await jsonRes.json();

        const imageCandidates = [playerData.avatar_url, playerData.thumbnail_url]
            .filter(Boolean)
            .map(url => new URL(url, 'https://bedrockviewer.com').toString());

        for (const imageUrl of imageCandidates) {
            const imageRes = await fetch(imageUrl);
            if (imageRes.ok) {
                return res.status(200).json({ url: imageUrl });
            }
        }

        return res.status(502).json({
            error: 'Failed to resolve a usable avatar image URL',
            attempted: imageCandidates,
        });
    } catch (error) {
        return res.status(500).json({ error: 'Server error fetching data' });
    }
}