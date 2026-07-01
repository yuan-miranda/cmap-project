export default async function handler(req, res) {
    const { tag } = req.query;
    if (!tag) return res.status(400).json({ error: 'Missing tag parameter' });

    try {
        const jsonRes = await fetch(`https://bedrockviewer.com/profile/${encodeURIComponent(tag)}/json`);
        if (!jsonRes.ok) return res.status(404).json({ error: 'Profile not found' });

        const playerData = await jsonRes.json();
        console.log(playerData);

        const avatarUrl = playerData.avatar_url;
        if (!avatarUrl) {
            return res.status(404).json({ error: 'Avatar URL not found in player data' });
        }

        const imageRes = await fetch(avatarUrl);
        if (!imageRes.ok) return res.status(500).json({ error: 'Failed to fetch avatar image' });

        const arrayBuffer = await imageRes.arrayBuffer();
        const buffer = Buffer.from(arrayBuffer);
        const mimeType = imageRes.headers.get('content-type') || 'image/png';
        const base64Data = `data:${mimeType};base64,${buffer.toString('base64')}`;

        return res.status(200).json({ base64: base64Data });
    } catch (error) {
        return res.status(500).json({ error: 'Server error fetching data' });
    }
}