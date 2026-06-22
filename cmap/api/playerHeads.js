export default async function handler(req, res) {
    const { tag } = req.query;
    const targetUrl = `https://mcprofile.io/api/v1/bedrock/gamertag/${encodeURIComponent(tag)}`;

    try {
        const response = await fetch(targetUrl, {
            method: 'GET',
            headers: {
                'Content-Type': 'application/json'
            }
        });

        if (!response.ok) {
            throw new Error(`HTTP error! status: ${response.status}`);
        }

        const data = await response.json();
        res.status(200).json(data);
    } catch (error) {
        res.status(500).json({ error: 'Failed to connect to mcprofile.io' });
    }
}