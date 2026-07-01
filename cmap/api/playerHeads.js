export default async function handler(req, res) {
    const { tag } = req.query;
    if (!tag) return res.status(400).json({ error: 'Missing tag parameter' });

    try {
        const jsonRes = await fetch(`https://bedrockviewer.com/profile/${encodeURIComponent(tag)}/json`);
        if (!jsonRes.ok) return res.status(404).json({ error: 'Profile not found' });

        const playerData = await jsonRes.json();
        const imageUrl = playerData.thumbnail_url
            ? new URL(playerData.thumbnail_url, 'https://bedrockviewer.com').toString()
            : playerData.avatar_url || null;

        if (!imageUrl) {
            return res.status(404).json({ error: 'Avatar URL not found in player data' });
        }

        return res.status(200).json({ url: imageUrl });
    } catch {
        return res.status(500).json({ error: 'Server error fetching data' });
    }
}